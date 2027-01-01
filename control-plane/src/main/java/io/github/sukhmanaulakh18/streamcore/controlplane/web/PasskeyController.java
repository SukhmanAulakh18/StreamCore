package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.CallerAuthentication;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Passkeys;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.SecondFactorService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in user's passkeys (ADR-0037); 404 until passkeys are configured. */
@RestController
@RequestMapping("/api/v1/me/second-factor/passkeys")
public class PasskeyController {

    public record AddRequest(String name, Passkeys.CredentialJson credential, String code) {}

    public record RemoveRequest(String code) {}

    private final SecondFactorService secondFactor;

    public PasskeyController(SecondFactorService secondFactor) {
        this.secondFactor = secondFactor;
    }

    @PostMapping("/options")
    @SessionOnly
    public Map<String, Object> options() {
        return secondFactor.passkeyCreationOptions(user());
    }

    @PostMapping
    @SessionOnly
    public ResponseEntity<SecondFactorService.Passkey> add(@RequestBody AddRequest body, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(secondFactor.addPasskey(user(), body.name(),
                body.credential(), body.code(), request.getRemoteAddr()));
    }

    @GetMapping
    @SessionOnly
    public List<SecondFactorService.Passkey> list() {
        return secondFactor.passkeys(user());
    }

    @DeleteMapping("/{id}")
    @SessionOnly
    public ResponseEntity<Void> remove(@PathVariable("id") UUID id, @RequestBody RemoveRequest body,
            HttpServletRequest request) {
        secondFactor.removePasskey(user(), id, body.code(), request.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    private static Caller.User user() {
        return (Caller.User) CallerAuthentication.current().orElseThrow(ApiException::unauthorized);
    }
}
