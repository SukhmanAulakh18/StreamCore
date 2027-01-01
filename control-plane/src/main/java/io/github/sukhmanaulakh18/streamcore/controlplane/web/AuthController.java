package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.PasswordResetService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.AuthService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Passkeys;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SecondFactorService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SessionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.UserView;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.Membership;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Registration, login, logout, password change and the current user. */
@RestController
@RequestMapping("/api/v1")
public class AuthController {

    public record RegisterRequest(String email, String password, String displayName, String inviteToken,
            String setupToken) {}

    public record LoginRequest(String email, String password) {}

    public record SecondFactorRequest(String code, String recoveryCode) {}

    /**
     * The password was right but nobody is signed in yet: send the code to {@code /auth/login/totp}, or, when
     * {@code passkey} is true, an assertion to {@code /auth/login/passkey}.
     */
    public record SecondFactorNeeded(boolean secondFactorRequired, boolean passkey) {}

    public record PasskeyLoginRequest(Passkeys.CredentialJson credential) {}

    public record PasswordRequest(String currentPassword, String newPassword) {}

    public record PasswordResetRequest(String token, String newPassword) {}

    /** {@code null} leaves a field as it is; {@code currentPassword} is needed only for a new email. */
    public record AccountRequest(String displayName, String email, String currentPassword) {}

    /** What a client needs to know to show the registration form, and which optional features are configured. */
    public record SetupStatus(boolean setupTokenRequired, boolean registrationOpen, Feature passkeys) {}

    public record Feature(boolean available) {}

    public record Me(UserView user, List<Membership> workspaces) {}

    private final AuthService auth;
    private final SessionService sessions;
    private final WorkspaceService workspaces;
    private final CookieCsrfTokenRepository csrf;
    private final UserRepository users;
    private final SecondFactorService secondFactor;
    private final PasswordResetService passwordReset;
    private final Passkeys passkeys;

    public AuthController(AuthService auth, SessionService sessions, WorkspaceService workspaces,
            CookieCsrfTokenRepository csrf, UserRepository users, SecondFactorService secondFactor,
            PasswordResetService passwordReset, Passkeys passkeys) {
        this.passkeys = passkeys;
        this.passwordReset = passwordReset;
        this.secondFactor = secondFactor;
        this.auth = auth;
        this.sessions = sessions;
        this.workspaces = workspaces;
        this.csrf = csrf;
        this.users = users;
    }

    /** Public. */
    @GetMapping("/auth/setup")
    public SetupStatus setup() {
        return new SetupStatus(auth.setupTokenRequired(), auth.registrationOpen(), new Feature(passkeys.enabled()));
    }

    @PostMapping("/auth/register")
    public ResponseEntity<Me> register(@RequestBody RegisterRequest body, HttpServletRequest request, HttpServletResponse response) {
        UserRepository.Account account = auth.register(body.email(), body.password(), body.displayName(), body.inviteToken(),
                body.setupToken(), request.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(signIn(account, SessionService.NONE, request, response));
    }

    /** Public: the one-time token is the credential. Signs nobody in. */
    @PostMapping("/auth/password-reset")
    public ResponseEntity<Void> resetPassword(@RequestBody PasswordResetRequest body, HttpServletRequest request) {
        passwordReset.reset(body.token(), body.newPassword(), request.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/auth/login")
    public ResponseEntity<Object> login(@RequestBody LoginRequest body, HttpServletRequest request,
            HttpServletResponse response) {
        AuthService.PasswordLogin login = auth.login(body.email(), body.password(), request.getRemoteAddr());
        if (login.secondFactorRequired()) {
            UUID userId = login.account().id();
            sessions.startPending(request, userId, secondFactor.challenge(userId), SecondFactorService.CHALLENGE_TTL);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(new SecondFactorNeeded(true, secondFactor.passkeyAvailable(userId)));
        }
        return ResponseEntity.ok(signIn(login.account(), SessionService.NONE, request, response));
    }

    @PostMapping("/auth/login/totp")
    public Me loginSecondFactor(@RequestBody SecondFactorRequest body, HttpServletRequest request,
            HttpServletResponse response) {
        SecondFactorService.SignedIn done = secondFactor.finishLogin(
                sessions.pendingChallenge(request.getSession(false)).orElse(null), body.code(), body.recoveryCode(),
                request.getRemoteAddr());
        return signIn(done.account(), done.mfa(), request, response);
    }

    @PostMapping("/auth/login/passkey/options")
    public Map<String, Object> passkeyLoginOptions(HttpServletRequest request) {
        return secondFactor.passkeyLoginOptions(
                sessions.pendingChallenge(request.getSession(false)).orElse(null));
    }

    @PostMapping("/auth/login/passkey")
    public Me loginPasskey(@RequestBody PasskeyLoginRequest body, HttpServletRequest request,
            HttpServletResponse response) {
        SecondFactorService.SignedIn done = secondFactor.finishPasskeyLogin(
                sessions.pendingChallenge(request.getSession(false)).orElse(null), body.credential(),
                request.getRemoteAddr());
        return signIn(done.account(), done.mfa(), request, response);
    }

    @PostMapping("/auth/logout")
    @SessionOnly
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        auth.recordLogout((Caller.User) CallerAuthentication.current().orElseThrow());
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/auth/password")
    @SessionOnly
    public ResponseEntity<Void> changePassword(@RequestBody PasswordRequest body, HttpServletRequest request) {
        Caller.User user = (Caller.User) CallerAuthentication.current().orElseThrow();
        auth.changePassword(user, body.currentPassword(), body.newPassword(), request.getRemoteAddr());
        HttpSession session = request.getSession(false);
        sessions.deleteOthers(user.id(), session == null ? null : session.getId());
        return ResponseEntity.noContent().build();
    }

    /** Session only; also makes sure the XSRF-TOKEN cookie is issued (the security chain does that for every response). */
    @GetMapping("/me")
    public Me me() {
        if (!(CallerAuthentication.current().orElseThrow(ApiException::unauthorized) instanceof Caller.User user)) {
            throw ApiException.unauthorized();
        }
        UserRepository.Account account = users.findById(user.id()).orElseThrow(ApiException::unauthorized);
        return new Me(account.view(), workspaces.allOf(user.id()));
    }

    @PatchMapping("/me")
    @SessionOnly
    public UserView updateMe(@RequestBody AccountRequest body, HttpServletRequest request) {
        Caller.User user = (Caller.User) CallerAuthentication.current().orElseThrow();
        if (auth.updateAccount(user, body.displayName(), body.email(), body.currentPassword(), request.getRemoteAddr())) {
            HttpSession session = request.getSession(false);
            sessions.deleteOthers(user.id(), session == null ? null : session.getId());
        }
        return users.findById(user.id()).orElseThrow(ApiException::unauthorized).view();
    }

    private Me signIn(UserRepository.Account account, String mfa, HttpServletRequest request,
            HttpServletResponse response) {
        sessions.start(request, account.id(), SessionService.PASSWORD, mfa);
        boolean hadToken = request.getCookies() != null && java.util.Arrays.stream(request.getCookies())
                .anyMatch(c -> "XSRF-TOKEN".equals(c.getName()));
        if (hadToken) {
            csrf.saveToken(csrf.generateToken(request), request, response);
        }
        return new Me(account.view(), workspaces.allOf(account.id()));
    }
}
