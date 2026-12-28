package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SessionService;
import io.github.sukhmanaulakh18.streamcore.controlplane.sso.OidcLogin;
import io.github.sukhmanaulakh18.streamcore.controlplane.sso.OidcProviders;
import io.github.sukhmanaulakh18.streamcore.controlplane.sso.SsoService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Single sign-on providers and the caller's linked identities (ADR-0029). */
@RestController
@RequestMapping("/api/v1/auth")
public class IdentityController {

    public record ProviderView(String id, String displayName) {}

    public record Providers(List<ProviderView> items) {}

    public record LinkStart(String redirectUrl) {}

    private final OidcProviders providers;
    private final OidcLogin login;
    private final SsoService sso;
    private final SessionService sessions;

    public IdentityController(OidcProviders providers, OidcLogin login, SsoService sso, SessionService sessions) {
        this.providers = providers;
        this.login = login;
        this.sso = sso;
        this.sessions = sessions;
    }

    /** Public: what the login page needs, and nothing else. */
    @GetMapping("/providers")
    public Providers providers() {
        return new Providers(providers.all().stream().map(p -> new ProviderView(p.id(), p.displayName())).toList());
    }

    @GetMapping("/identities")
    @SessionOnly
    public SsoService.Identities identities() {
        return sso.identitiesOf(user().id());
    }

    @PostMapping("/identities/{providerId}/link")
    @SessionOnly
    public LinkStart link(@PathVariable String providerId, HttpServletRequest request) {
        OidcProviders.Provider provider = providers.find(providerId).orElseThrow(() -> ApiException.notFound("Provider"));
        return new LinkStart(login.startLink(request, user().id(), provider.id()));
    }

    /** Also ends the user's other sessions, as a password change does. */
    @DeleteMapping("/identities/{identityId}")
    @SessionOnly
    public ResponseEntity<Void> unlink(@PathVariable String identityId, HttpServletRequest request) {
        UUID id;
        try {
            id = UUID.fromString(identityId);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound("Identity");
        }
        Caller.User user = user();
        sso.unlink(user.id(), id);
        HttpSession session = request.getSession(false);
        sessions.deleteOthers(user.id(), session == null ? null : session.getId());
        return ResponseEntity.noContent().build();
    }

    private static Caller.User user() {
        if (!(CallerAuthentication.current().orElseThrow(ApiException::unauthorized) instanceof Caller.User user)) {
            throw ApiException.unauthorized();
        }
        return user;
    }
}
