package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.Webhook;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookService;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.SessionOnly;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workspaces/{ws}/webhooks")
public class WebhookController {

    private final WebhookService webhooks;

    public WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @GetMapping
    @MinRole(Role.ADMIN)
    public WebhookList list(WorkspaceContext ctx) {
        return new WebhookList(webhooks.list(ctx.id()), null, webhooks.anyHostAllowed());
    }

    /** {@code hostsAllowed} is false while the operator's webhook allowlist is empty, so no webhook can be added. */
    public record WebhookList(List<Webhook> items, String nextCursor, boolean hostsAllowed) {}

    @GetMapping("/{webhookId}")
    @MinRole(Role.ADMIN)
    public Webhook get(WorkspaceContext ctx, @PathVariable String webhookId) {
        return webhooks.get(ctx.id(), id(webhookId));
    }

    @PostMapping
    @MinRole(Role.ADMIN)
    @SessionOnly
    public ResponseEntity<WebhookService.Created> create(WorkspaceContext ctx, @RequestBody WebhookService.Create body) {
        return ResponseEntity.status(201)
                .body(webhooks.create(ctx.id(), ((Caller.User) ctx.caller()).id(), body));
    }

    @PatchMapping("/{webhookId}")
    @MinRole(Role.ADMIN)
    @SessionOnly
    public Webhook update(WorkspaceContext ctx, @PathVariable String webhookId,
            @RequestBody WebhookService.Update body) {
        return webhooks.update(ctx.id(), id(webhookId), body);
    }

    @DeleteMapping("/{webhookId}")
    @MinRole(Role.ADMIN)
    @SessionOnly
    public ResponseEntity<Void> delete(WorkspaceContext ctx, @PathVariable String webhookId) {
        webhooks.delete(ctx.id(), id(webhookId));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{webhookId}/test")
    @MinRole(Role.ADMIN)
    public ResponseEntity<Map<String, UUID>> test(WorkspaceContext ctx, @PathVariable String webhookId) {
        return ResponseEntity.status(202).body(Map.of("deliveryId", webhooks.test(ctx.id(), id(webhookId))));
    }

    @GetMapping("/{webhookId}/deliveries")
    @MinRole(Role.ADMIN)
    public Paging.Page<Webhook.Delivery> deliveries(WorkspaceContext ctx, @PathVariable String webhookId) {
        return new Paging.Page<>(webhooks.deliveries(ctx.id(), id(webhookId)), null);
    }

    private static UUID id(String value) {
        return WorkspaceController.uuid(value, "Webhook");
    }
}
