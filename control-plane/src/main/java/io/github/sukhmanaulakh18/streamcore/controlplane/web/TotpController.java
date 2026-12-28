package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SecondFactorService;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SessionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in user's TOTP second factor (ADR-0029). */
@RestController
@RequestMapping("/api/v1/auth/totp")
public class TotpController {

    public record CodeRequest(String code) {}

    public record DisableRequest(String password, String code) {}

    private final SecondFactorService secondFactor;
    private final SessionService sessions;

    public TotpController(SecondFactorService secondFactor, SessionService sessions) {
        this.secondFactor = secondFactor;
        this.sessions = sessions;
    }

    @GetMapping
    @SessionOnly
    public SecondFactorService.Status status() {
        return secondFactor.status(user());
    }

    @PostMapping("/enrolment")
    @SessionOnly
    public SecondFactorService.NewSecret enrol(@RequestBody(required = false) CodeRequest body,
            HttpServletRequest request) {
        return secondFactor.enrol(user(), body == null ? null : body.code(), request.getRemoteAddr());
    }

    @PostMapping("/enrolment/confirm")
    @SessionOnly
    public SecondFactorService.RecoveryCodes confirm(@RequestBody CodeRequest body, HttpServletRequest request) {
        SecondFactorService.RecoveryCodes codes = secondFactor.confirm(user(), body.code(), request.getRemoteAddr());
        // This session has just shown the factor.
        sessions.setMfa(request.getSession(false), SessionService.TOTP);
        return codes;
    }

    /** Also ends the user's other sessions, which may count the factor as satisfied. */
    @DeleteMapping
    @SessionOnly
    public ResponseEntity<Void> disable(@RequestBody DisableRequest body, HttpServletRequest request) {
        Caller.User user = user();
        secondFactor.disable(user, body.password(), body.code(), request.getRemoteAddr());
        HttpSession session = request.getSession(false);
        sessions.deleteOthers(user.id(), session == null ? null : session.getId());
        sessions.clearMfa(session);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/recovery-codes")
    @SessionOnly
    public SecondFactorService.RecoveryCodes regenerate(@RequestBody CodeRequest body, HttpServletRequest request) {
        return secondFactor.regenerate(user(), body.code(), request.getRemoteAddr());
    }

    private static Caller.User user() {
        return (Caller.User) CallerAuthentication.current().orElseThrow(ApiException::unauthorized);
    }
}
