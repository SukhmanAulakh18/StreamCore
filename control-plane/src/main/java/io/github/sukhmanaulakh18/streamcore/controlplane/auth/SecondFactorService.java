package io.github.sukhmanaulakh18.streamcore.controlplane.auth;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.crypto.CredentialCipher;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The second factor: TOTP and recovery codes (ADR-0029, M12.2) and passkeys (ADR-0037), and the second step of a
 * password login. Every code, password or passkey check goes through the login limiter, per account and per address.
 *
 * <p>A recovery code is 80 random bits, stored as HMAC-SHA256 under a random per-user key that lives in the same
 * envelope as the TOTP secret. So the database alone cannot test guesses, rotating the keyring needs no new codes (only
 * the envelope is re-wrapped), and checking one costs no slow hash, which at 80 bits would add nothing.
 */
@Service
public class SecondFactorService {

    public static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    static final int CHALLENGE_ATTEMPTS = 5;
    static final int RECOVERY_CODES = 10;
    private static final int SECRET_BYTES = 20;
    private static final int PEPPER_BYTES = 32;
    private static final int RECOVERY_BYTES = 10;
    private static final int PASSKEY_CHALLENGE_BYTES = 32;
    private static final int PASSKEY_NAME_MAX = 64;
    /** Takes the place of the workspace id in the envelope's authenticated data; the row id is the user's. */
    private static final UUID SCOPE =
            UUID.nameUUIDFromBytes("streamcore:user-totp".getBytes(StandardCharsets.UTF_8));
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Status(boolean enabled, int recoveryCodesRemaining) {}

    public record NewSecret(String secret, String otpauthUri) {}

    public record RecoveryCodes(List<String> recoveryCodes) {}

    /**
     * How a pending login was finished: {@code mfa} is {@link SessionService#TOTP}, {@link SessionService#RECOVERY} or
     * {@link SessionService#PASSKEY}.
     */
    public record SignedIn(UserRepository.Account account, String mfa) {}

    public record Passkey(UUID id, String name, Instant createdAt, Instant lastUsedAt) {}

    private record Pending(UUID challengeId, UserRepository.Account account, byte[] totp) {}

    private record Secrets(byte[] totp, byte[] pepper) {}

    private final TotpRepository repository;
    private final UserRepository users;
    private final PasswordService passwords;
    private final LoginRateLimiter limiter;
    private final CredentialCipher cipher;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final Clock clock;
    private final Passkeys passkeys;
    private final PasskeyRepository passkeyRepository;

    public SecondFactorService(TotpRepository repository, UserRepository users, PasswordService passwords,
            LoginRateLimiter limiter, CredentialCipher cipher, WorkspaceTx tx, AuditLog audit, Clock clock,
            Passkeys passkeys, PasskeyRepository passkeyRepository) {
        this.passkeys = passkeys;
        this.passkeyRepository = passkeyRepository;
        this.repository = repository;
        this.users = users;
        this.passwords = passwords;
        this.limiter = limiter;
        this.cipher = cipher;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    public boolean isActive(UUID userId) {
        return repository.isActive(userId);
    }

    public Status status(Caller.User user) {
        boolean enabled = repository.isActive(user.id());
        return new Status(enabled, enabled ? repository.recoveryHashes(user.id()).size() : 0);
    }

    /**
     * A new secret, kept pending until {@link #confirm}. Replacing an active one needs a code from it, or a recovery
     * code when the device is lost.
     */
    public NewSecret enrol(Caller.User user, String code, String address) {
        byte[] current = repository.find(user.id()).map(TotpRepository.Enrolment::secret).orElse(null);
        if (current != null) {
            require("code", "enrol", user, address, () -> useAnyCode(user.id(), current, code));
        }
        byte[] totp = random(SECRET_BYTES);
        byte[] plaintext = Arrays.copyOf(totp, SECRET_BYTES + PEPPER_BYTES);
        System.arraycopy(random(PEPPER_BYTES), 0, plaintext, SECRET_BYTES, PEPPER_BYTES);
        byte[] envelope = cipher.encrypt(SCOPE, user.id(), plaintext);
        tx.inTransaction(() -> {
            repository.savePending(user.id(), envelope, cipher.keyId(envelope));
            audit.append(null, "auth.totp_enrolment_started", null, Map.of());
            return null;
        });
        String base32 = Totp.base32(totp);
        return new NewSecret(base32, Totp.uri(user.email(), base32));
    }

    /** The first code from the pending secret turns the second factor on; the recovery codes are returned once. */
    public RecoveryCodes confirm(Caller.User user, String code, String address) {
        byte[] pending = repository.find(user.id()).map(TotpRepository.Enrolment::pending).orElse(null);
        if (pending == null) {
            throw ApiException.conflict("No enrolment is waiting. Start again.");
        }
        Secrets secrets = open(user.id(), pending);
        long[] step = new long[1];
        require("code", "confirm", user, address, () -> {
            OptionalLong match = match(secrets.totp(), code);
            match.ifPresent(s -> step[0] = s);
            return match.isPresent();
        });
        List<String> codes = newCodes();
        tx.inTransaction(() -> {
            if (!repository.activate(user.id(), pending, step[0], clock.instant())) {
                throw ApiException.conflict("The enrolment changed. Start again.");
            }
            repository.replaceRecoveryCodes(user.id(), hashes(secrets.pepper(), codes));
            audit.append(null, "auth.totp_enabled", null, Map.of());
            return null;
        });
        return new RecoveryCodes(codes);
    }

    /** Turns the second factor off. An account made by single sign-on has no password to give. */
    public void disable(Caller.User user, String password, String code, String address) {
        byte[] current = active(user.id());
        String hash = users.findById(user.id()).orElseThrow(ApiException::unauthorized).passwordHash();
        if (hash != null) {
            if (password == null || password.length() > 128) {
                throw ApiException.validation("password", "Is required.");
            }
            require("password", "disable", user, address, () -> passwords.matches(password, hash));
        }
        require("code", "disable", user, address, () -> useAnyCode(user.id(), current, code));
        tx.inTransaction(() -> {
            repository.delete(user.id());
            audit.append(null, "auth.totp_disabled", null, Map.of());
            return null;
        });
    }

    public RecoveryCodes regenerate(Caller.User user, String code, String address) {
        byte[] current = active(user.id());
        require("code", "recovery-codes", user, address, () -> useTotp(user.id(), current, code));
        List<String> codes = newCodes();
        tx.inTransaction(() -> {
            repository.replaceRecoveryCodes(user.id(), hashes(open(user.id(), current).pepper(), codes));
            audit.append(null, "auth.recovery_codes_regenerated", null, Map.of());
            return null;
        });
        return new RecoveryCodes(codes);
    }

    /** A password was right for an account with a second factor: the id of the pending login. */
    public UUID challenge(UUID userId) {
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        tx.inTransaction(() -> {
            repository.createChallenge(id, userId, now, now.plus(CHALLENGE_TTL));
            return null;
        });
        return id;
    }

    /** The second step. Exactly one of {@code code} and {@code recoveryCode}; five failures end the pending login. */
    public SignedIn finishLogin(UUID challengeId, String code, String recoveryCode, String address) {
        if ((code == null) == (recoveryCode == null)) {
            throw ApiException.validation("code", "Give either code or recoveryCode.");
        }
        Pending pending = pending(challengeId);
        UUID userId = pending.account().id();
        if (recoveryCode == null) {
            return secondStep(pending, address, SessionService.TOTP, "invalid-code", "The code is not correct.",
                    () -> useTotp(userId, pending.totp(), code));
        }
        return secondStep(pending, address, SessionService.RECOVERY, "invalid-code", "The code is not correct.",
                () -> useRecovery(userId, pending.totp(), recoveryCode));
    }

    // ---- passkeys (ADR-0037) ---------------------------------------------------------------------------------

    /** Whether a pending login of this user can be finished with a passkey. */
    public boolean passkeyAvailable(UUID userId) {
        return passkeys.enabled() && passkeyRepository.exists(userId);
    }

    /** The options for {@code navigator.credentials.create}. */
    public Map<String, Object> passkeyCreationOptions(Caller.User user) {
        passkeys.requireEnabled();
        active(user.id());
        byte[] challenge = newPasskeyChallenge(user.id(), null, PasskeyRepository.Purpose.REGISTER);
        List<byte[]> exclude = passkeyRepository.list(user.id()).stream()
                .map(PasskeyRepository.Credential::credentialId).toList();
        return passkeys.creationOptions(user, challenge, exclude, CHALLENGE_TTL);
    }

    /** Adding a passkey takes a current TOTP code, so a borrowed session cannot add one. */
    public Passkey addPasskey(Caller.User user, String name, Passkeys.CredentialJson credential, String code,
            String address) {
        passkeys.requireEnabled();
        byte[] current = active(user.id());
        String label = name == null ? "" : name.strip();
        if (label.isEmpty() || label.length() > PASSKEY_NAME_MAX || label.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.validation("name", "Give a name of at most " + PASSKEY_NAME_MAX + " characters.");
        }
        if (credential == null || credential.response() == null) {
            throw ApiException.validation("credential", "Is required.");
        }
        require("code", "passkey-add", user, address, () -> useTotp(user.id(), current, code));
        Passkeys.NewCredential verified = passkeyRepository
                .takeChallenge(user.id(), null, PasskeyRepository.Purpose.REGISTER, clock.instant())
                .flatMap(challenge -> passkeys.verifyRegistration(credential, challenge))
                .orElseThrow(() -> ApiException.validation("credential", "Was not accepted. Start again."));
        var stored = new PasskeyRepository.Credential(UUID.randomUUID(), verified.credentialId(), verified.publicKey(),
                verified.signCount(), label, clock.instant().truncatedTo(ChronoUnit.MICROS), null);
        tx.inTransaction(() -> {
            if (!repository.lockActive(user.id())) {
                throw ApiException.conflict("The second factor is not set up.");
            }
            if (!passkeyRepository.insert(user.id(), stored)) {
                throw ApiException.conflict("This passkey is already registered.");
            }
            audit.append(null, "auth.passkey_added", null,
                    Map.of("passkeyId", stored.id().toString(), "name", label));
            return null;
        });
        return view(stored);
    }

    public List<Passkey> passkeys(Caller.User user) {
        passkeys.requireEnabled();
        return passkeyRepository.list(user.id()).stream().map(SecondFactorService::view).toList();
    }

    /** Takes a TOTP or recovery code, like turning the factor off. */
    public void removePasskey(Caller.User user, UUID id, String code, String address) {
        passkeys.requireEnabled();
        byte[] current = active(user.id());
        if (passkeyRepository.list(user.id()).stream().noneMatch(p -> p.id().equals(id))) {
            throw ApiException.notFound("Passkey");
        }
        require("code", "passkey-remove", user, address, () -> useAnyCode(user.id(), current, code));
        tx.inTransaction(() -> {
            if (!passkeyRepository.delete(user.id(), id)) {
                throw ApiException.notFound("Passkey");
            }
            audit.append(null, "auth.passkey_removed", null, Map.of("passkeyId", id.toString()));
            return null;
        });
    }

    /** The options for {@code navigator.credentials.get} for a pending login. */
    public Map<String, Object> passkeyLoginOptions(UUID challengeId) {
        passkeys.requireEnabled();
        UUID userId = pending(challengeId).account().id();
        List<byte[]> allow = passkeyRepository.list(userId).stream()
                .map(PasskeyRepository.Credential::credentialId).toList();
        if (allow.isEmpty()) {
            throw loginExpired();
        }
        byte[] challenge = newPasskeyChallenge(userId, challengeId, PasskeyRepository.Purpose.LOGIN);
        return passkeys.requestOptions(challenge, allow, CHALLENGE_TTL);
    }

    /** The second step with a passkey; a failure counts like a wrong code. */
    public SignedIn finishPasskeyLogin(UUID challengeId, Passkeys.CredentialJson credential, String address) {
        passkeys.requireEnabled();
        if (credential == null || credential.response() == null) {
            throw ApiException.validation("credential", "Is required.");
        }
        Pending pending = pending(challengeId);
        if (!passkeyRepository.exists(pending.account().id())) {
            throw loginExpired();
        }
        return secondStep(pending, address, SessionService.PASSKEY, "invalid-passkey", "The passkey was not accepted.",
                () -> usePasskey(pending, credential, address));
    }

    private boolean usePasskey(Pending pending, Passkeys.CredentialJson credential, String address) {
        UUID userId = pending.account().id();
        byte[] challenge = passkeyRepository.takeChallenge(userId, pending.challengeId(),
                PasskeyRepository.Purpose.LOGIN, clock.instant()).orElse(null);
        PasskeyRepository.Credential stored = passkeys.credentialId(credential)
                .flatMap(id -> passkeyRepository.find(userId, id)).orElse(null);
        if (challenge == null || stored == null) {
            return false;
        }
        OptionalLong counter = passkeys.verifyAssertion(userId, credential, stored, challenge);
        if (counter.isEmpty()) {
            return false;
        }
        if (passkeyRepository.used(stored.id(), counter.getAsLong(), clock.instant())) {
            return true;
        }
        tx.inTransaction(() -> {
            audit.append(null, actor(pending.account()), "auth.passkey_counter_regressed", null,
                    Map.of("ip", address, "passkeyId", stored.id().toString()));
            return null;
        });
        return false;
    }

    private byte[] newPasskeyChallenge(UUID userId, UUID loginChallengeId, PasskeyRepository.Purpose purpose) {
        byte[] challenge = random(PASSKEY_CHALLENGE_BYTES);
        Instant now = clock.instant();
        tx.inTransaction(() -> {
            passkeyRepository.saveChallenge(userId, loginChallengeId, purpose, challenge, now, now.plus(CHALLENGE_TTL));
            return null;
        });
        return challenge;
    }

    private static Passkey view(PasskeyRepository.Credential c) {
        return new Passkey(c.id(), c.name(), c.createdAt(), c.lastUsedAt());
    }

    // ---- the pending login -----------------------------------------------------------------------------------

    private Pending pending(UUID challengeId) {
        UUID userId = challengeId == null ? null : repository.challengeUser(challengeId).orElse(null);
        if (userId == null) {
            throw loginExpired();
        }
        UserRepository.Account account = users.findById(userId).orElseThrow(SecondFactorService::loginExpired);
        byte[] current = repository.find(userId).map(TotpRepository.Enrolment::secret).orElse(null);
        if (current == null) {
            throw loginExpired();
        }
        return new Pending(challengeId, account, current);
    }

    private static AuditActor actor(UserRepository.Account account) {
        return new AuditActor("user", account.id(), account.email());
    }

    private SignedIn secondStep(Pending pending, String address, String mfa, String errorType, String detail,
            BooleanSupplier check) {
        UUID challengeId = pending.challengeId();
        UserRepository.Account account = pending.account();
        reserve(account.email(), address);
        boolean ok;
        int attempt;
        try {
            attempt = repository.claimAttempt(challengeId, clock.instant(), CHALLENGE_ATTEMPTS)
                    .orElseThrow(SecondFactorService::loginExpired);
            ok = check.getAsBoolean();
            if (!ok) {
                limiter.recordFailure(account.email(), address);
            }
        } finally {
            limiter.release(account.email(), address);
        }
        AuditActor actor = actor(account);
        if (!ok) {
            tx.inTransaction(() -> {
                audit.append(null, actor, "auth.second_factor_failed", null, Map.of("ip", address, "during", "login"));
                return null;
            });
            if (attempt >= CHALLENGE_ATTEMPTS) {
                throw loginExpired();
            }
            throw new ApiException(HttpStatus.UNAUTHORIZED, errorType, "Unauthorized", detail, List.of());
        }
        limiter.clearEmail(account.email());
        tx.inTransaction(() -> {
            repository.deleteChallenge(challengeId);
            audit.append(null, actor, "auth.login", null, Map.of("ip", address, "mfa", mfa));
            if (mfa.equals(SessionService.RECOVERY)) {
                audit.append(null, actor, "auth.recovery_code_used", null,
                        Map.of("remaining", repository.recoveryHashes(account.id()).size()));
            }
            return null;
        });
        return new SignedIn(account, mfa);
    }

    private static ApiException loginExpired() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "login-expired", "Unauthorized",
                "This sign-in has expired. Enter your email and password again.", List.of());
    }

    private byte[] active(UUID userId) {
        byte[] current = repository.find(userId).map(TotpRepository.Enrolment::secret).orElse(null);
        if (current == null) {
            throw ApiException.conflict("The second factor is not set up.");
        }
        return current;
    }

    private void reserve(String email, String address) {
        limiter.reserve(email, address).ifPresent(wait -> {
            throw ApiException.tooManyRequests(Math.max(1, (wait.toMillis() + 999) / 1000));
        });
    }

    /** A check by a signed-in user: a failure is a 400 on the field (401 would mean the session is invalid). */
    private void require(String field, String during, Caller.User user, String address, BooleanSupplier check) {
        reserve(user.email(), address);
        boolean ok;
        try {
            ok = check.getAsBoolean();
            if (!ok) {
                limiter.recordFailure(user.email(), address);
            }
        } finally {
            limiter.release(user.email(), address);
        }
        if (!ok) {
            tx.inTransaction(() -> {
                audit.append(null, "auth.second_factor_failed", null, Map.of("ip", address, "during", during));
                return null;
            });
            throw ApiException.validation(field, "Is not correct.");
        }
    }

    private Secrets open(UUID userId, byte[] envelope) {
        byte[] plaintext = cipher.decrypt(SCOPE, userId, envelope);
        return new Secrets(Arrays.copyOf(plaintext, SECRET_BYTES),
                Arrays.copyOfRange(plaintext, SECRET_BYTES, plaintext.length));
    }

    private OptionalLong match(byte[] totp, String code) {
        return code == null ? OptionalLong.empty() : Totp.matchingStep(totp, code.replace(" ", ""), clock.instant());
    }

    private boolean useTotp(UUID userId, byte[] envelope, String code) {
        OptionalLong step = match(open(userId, envelope).totp(), code);
        return step.isPresent() && repository.useStep(userId, step.getAsLong());
    }

    private boolean useRecovery(UUID userId, byte[] envelope, String code) {
        if (code == null || code.length() > 40) {
            return false;
        }
        byte[] wanted = hash(open(userId, envelope).pepper(), code);
        boolean found = false;
        for (byte[] stored : repository.recoveryHashes(userId)) {
            found |= MessageDigest.isEqual(stored, wanted);
        }
        return found && repository.useRecoveryCode(userId, wanted);
    }

    private boolean useAnyCode(UUID userId, byte[] envelope, String code) {
        return code != null && (code.replace(" ", "").length() == Totp.DIGITS
                ? useTotp(userId, envelope, code) : useRecovery(userId, envelope, code));
    }

    private static List<String> newCodes() {
        List<String> codes = new ArrayList<>(RECOVERY_CODES);
        for (int i = 0; i < RECOVERY_CODES; i++) {
            String c = Totp.base32(random(RECOVERY_BYTES));
            codes.add(c.substring(0, 4) + "-" + c.substring(4, 8) + "-" + c.substring(8, 12) + "-" + c.substring(12));
        }
        return codes;
    }

    private static List<byte[]> hashes(byte[] pepper, List<String> codes) {
        return codes.stream().map(c -> hash(pepper, c)).toList();
    }

    /** Case, spaces and hyphens do not matter. */
    private static byte[] hash(byte[] pepper, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            return mac.doFinal(code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] random(int bytes) {
        byte[] out = new byte[bytes];
        RANDOM.nextBytes(out);
        return out;
    }
}
