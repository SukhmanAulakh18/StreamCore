package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditActor;
import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** The account rules of single sign-on (ADR-0029). The protocol itself is Spring Security's. */
@Service
public class SsoService {

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@\\p{Cntrl}]+@[^\\s@\\p{Cntrl}]+\\.[^\\s@\\p{Cntrl}]+$");

    /** What a validated ID token says. */
    public record Claims(String issuer, String subject, String email, boolean emailVerified, String name) {}

    public record IdentityView(UUID id, String providerId, String providerName, String email, java.time.Instant createdAt,
            java.time.Instant lastLoginAt) {}

    public record Identities(List<IdentityView> items, boolean hasPassword) {}

    private final OidcProviders providers;
    private final IdentityRepository identities;
    private final UserRepository users;
    private final WorkspaceTx tx;
    private final AuditLog audit;
    private final JdbcClient jdbc;
    private final Clock clock;

    public SsoService(OidcProviders providers, IdentityRepository identities, UserRepository users, WorkspaceTx tx,
            AuditLog audit, JdbcClient jdbc, Clock clock) {
        this.providers = providers;
        this.identities = identities;
        this.users = users;
        this.tx = tx;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    private static String email(String claim) {
        if (claim == null) {
            return null;
        }
        String email = claim.strip().toLowerCase(Locale.ROOT);
        return email.length() <= 254 && EMAIL.matcher(email).matches() ? email : null;
    }

    private static String displayName(String name, String email) {
        String clean = name == null ? "" : name.replaceAll("\\p{Cntrl}", " ").strip();
        if (clean.isEmpty()) {
            clean = email.substring(0, email.indexOf('@'));
        }
        return clean.length() <= 100 ? clean : clean.substring(0, clean.offsetByCodePoints(0, clean.codePointCount(0, 100) - 1));
    }

    /** The account of this identity, creating one for an allowed, verified and unused email. */
    public UserRepository.Account signIn(OidcProviders.Provider provider, Claims claims, String address) {
        return tx.inTransaction(() -> {
            // The registration lock: first account, email uniqueness and the identity are decided one at a time.
            jdbc.sql("select pg_advisory_xact_lock(hashtextextended('register', 0))").query((rs, i) -> 1).single();
            String email = email(claims.email());
            IdentityRepository.Identity identity = identities.find(claims.issuer(), claims.subject()).orElse(null);
            UserRepository.Account account;
            if (identity != null) {
                account = users.findById(identity.userId()).orElseThrow(() -> new SsoRefusal(SsoRefusal.Reason.FAILED));
            } else {
                account = create(provider, claims, email);
                identity = identities.insert(account.id(), provider.id(), claims.issuer(), claims.subject(), email,
                                claims.emailVerified())
                        .orElseThrow(() -> new SsoRefusal(SsoRefusal.Reason.FAILED));
            }
            identities.recordLogin(identity.id(), provider.id(), email, claims.emailVerified(), clock.instant());
            audit.append(null, actor(account), "auth.sso_login", identity.id().toString(),
                    Map.of("provider", provider.id(), "ip", address));
            return account;
        });
    }

    private static void requireAllowedEmail(OidcProviders.Provider provider, Claims claims, String email) {
        if (!claims.emailVerified() || email == null) {
            throw new SsoRefusal(SsoRefusal.Reason.EMAIL_UNVERIFIED);
        }
        if (!provider.allowedEmailDomains().contains(email.substring(email.indexOf('@') + 1))) {
            throw new SsoRefusal(SsoRefusal.Reason.DOMAIN_NOT_ALLOWED);
        }
    }

    /**
     * The account of a new identity: a new one, or the one SCIM provisioned for this email and nobody has signed in to
     * yet (no password and no identity; ADR-0029). The same verified, allowed email is needed for both.
     */
    private UserRepository.Account create(OidcProviders.Provider provider, Claims claims, String email) {
        requireAllowedEmail(provider, claims, email);
        var provisioned = users.findByEmail(email)
                .filter(a -> a.passwordHash() == null && identities.ofUser(a.id()).isEmpty());
        if (provisioned.isPresent()) {
            return provisioned.get();
        }
        // The first account owns the installation, and only registration (with the setup token) may create it.
        if (!users.anyExist()) {
            throw new SsoRefusal(SsoRefusal.Reason.NOT_READY);
        }
        UserRepository.Account account = users.insert(email, displayName(claims.name(), email), null)
                .orElseThrow(() -> new SsoRefusal(SsoRefusal.Reason.ACCOUNT_EXISTS));
        audit.append(null, actor(account), "auth.registered", account.id().toString(),
                Map.of("via", "sso", "provider", provider.id()));
        return account;
    }

    /**
     * Attaches the identity to a signed-in user. Linking the same identity again changes nothing. A provider with allowed
     * domains links only a verified email of one of them, so a personal identity cannot stand in for the company's.
     */
    public void link(UUID userId, OidcProviders.Provider provider, Claims claims, String address) {
        if (!provider.allowedEmailDomains().isEmpty()) {
            requireAllowedEmail(provider, claims, email(claims.email()));
        }
        tx.inTransaction(() -> {
            identities.lockUser(userId);
            UserRepository.Account account = users.findById(userId)
                    .orElseThrow(() -> new SsoRefusal(SsoRefusal.Reason.FAILED));
            var created = identities.insert(userId, provider.id(), claims.issuer(), claims.subject(), email(claims.email()),
                    claims.emailVerified());
            if (created.isEmpty()) {
                if (identities.find(claims.issuer(), claims.subject()).filter(i -> i.userId().equals(userId)).isEmpty()) {
                    throw new SsoRefusal(SsoRefusal.Reason.IDENTITY_IN_USE);
                }
                return null;
            }
            audit.append(null, actor(account), "auth.identity_linked", created.get().id().toString(),
                    Map.of("provider", provider.id(), "ip", address));
            return null;
        });
    }

    public Identities identitiesOf(UUID userId) {
        UserRepository.Account account = users.findById(userId).orElseThrow(ApiException::unauthorized);
        return new Identities(identities.ofUser(userId).stream()
                .map(i -> new IdentityView(i.id(), i.providerId(),
                        providers.find(i.providerId()).map(OidcProviders.Provider::displayName).orElse(i.providerId()),
                        i.email(), i.createdAt(), i.lastLoginAt()))
                .toList(), account.passwordHash() != null);
    }

    /** Refused when nothing else would let the user sign in: no password and no identity of a configured provider. */
    public void unlink(UUID userId, UUID identityId) {
        tx.inTransaction(() -> {
            identities.lockUser(userId);
            List<IdentityRepository.Identity> own = identities.ofUser(userId);
            IdentityRepository.Identity identity = own.stream().filter(i -> i.id().equals(identityId)).findFirst()
                    .orElseThrow(() -> ApiException.notFound("Identity"));
            UserRepository.Account account = users.findById(userId).orElseThrow(ApiException::unauthorized);
            boolean other = account.passwordHash() != null || own.stream()
                    .anyMatch(i -> !i.id().equals(identityId) && providers.find(i.providerId()).isPresent());
            if (!other) {
                throw ApiException.conflict("This is your only way to sign in, so it cannot be unlinked.");
            }
            identities.delete(identityId);
            audit.append(null, actor(account), "auth.identity_unlinked", identityId.toString(),
                    Map.of("provider", identity.providerId()));
            return null;
        });
    }

    /** {@code reason} must already be a fixed word: nothing a provider or browser sent is recorded. */
    public void recordRefusal(String providerId, UUID userId, String reason, String address) {
        tx.inTransaction(() -> {
            String label = userId == null ? "anonymous"
                    : users.findById(userId).map(UserRepository.Account::email).orElse("anonymous");
            audit.append(null, new AuditActor("user", userId, label), "auth.sso_refused", null,
                    Map.of("provider", providerId, "reason", reason, "ip", address));
            return null;
        });
    }

    private static AuditActor actor(UserRepository.Account account) {
        return new AuditActor("user", account.id(), account.email());
    }
}
