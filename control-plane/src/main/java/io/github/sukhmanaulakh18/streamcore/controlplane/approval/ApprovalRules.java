package io.github.sukhmanaulakh18.streamcore.controlplane.approval;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Caller;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The rules every request that waits for approval shares (replays, ADR-0019; offset resets, ADR-0038): the
 * Idempotency-Key, who a caller's action is attributed to, and what approving into a production cluster takes.
 */
@Component
public class ApprovalRules {

    private static final int KEY_MIN = 8;
    private static final int KEY_MAX = 100;

    private final JdbcClient jdbc;
    private final WorkspaceTx tx;
    private final WorkspaceSettingsService settings;

    public ApprovalRules(JdbcClient jdbc, WorkspaceTx tx, WorkspaceSettingsService settings) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.settings = settings;
    }

    public static void requireIdempotencyKey(String key) {
        if (key == null || key.length() < KEY_MIN || key.length() > KEY_MAX) {
            throw ApiException.validation("Idempotency-Key", "Is required and must be " + KEY_MIN + " to " + KEY_MAX
                    + " characters.");
        }
    }

    /** The user a caller's action is attributed to; an API key's is whoever created the key. */
    public UUID userOf(UUID ws, Caller caller) {
        return switch (caller) {
            case Caller.User u -> u.id();
            case Caller.Token t -> t.userId();
            case Caller.Key k -> tx.inWorkspace(ws, () -> jdbc
                            .sql("select created_by from api_keys where workspace_id = :ws and id = :id")
                            .param("ws", ws).param("id", k.id()).query((rs, i) -> rs.getObject(1, UUID.class)).optional())
                    .orElseThrow(ApiException::unauthorized);
        };
    }

    /**
     * What approving into a cluster that is not a sandbox takes: a signed-in admin who typed the name.
     *
     * @param noun what is approved, for example "replay".
     */
    public static void requireProductionApprover(WorkspaceContext ctx, String noun, String why, String field,
            String expected, String expectedName, String typed) {
        if (ctx.caller() instanceof Caller.Token || ctx.caller() instanceof Caller.Key) {
            // The typed confirmation is a human step (ADR-0024): an access token or a workspace API key may plan a
            // production request but never approve it.
            throw ApiException.forbidden("A production " + noun + " cannot be approved with an access token or an API "
                    + "key; an admin approves it in the console.");
        }
        if (!ctx.role().atLeast(Role.ADMIN)) {
            throw ApiException.forbidden("A production " + noun + " (" + why + ") needs an admin.");
        }
        if (typed == null || !typed.equals(expected)) {
            throw ApiException.forbidden("A production " + noun + " needs " + field + " equal to " + expectedName + ".");
        }
    }

    /** The second approver guardrail (ADR-0026), and what a model's proposal needs on top of it (ADR-0028). */
    public void requireSecondApprover(UUID ws, String noun, boolean production, UUID approver, UUID requester,
            boolean proposedByModel) {
        if (production && approver.equals(requester) && settings.requiresSecondApprover(ws)) {
            throw ApiException.forbidden("A second admin must approve this " + noun + ": you planned it.");
        }
        // A model's proposal is allowed into production only with a second approver, still at approval.
        if (production && proposedByModel && !settings.requiresSecondApprover(ws)) {
            throw ApiException.conflict("A model proposed this " + noun + ", so approving it into a production cluster "
                    + "needs the workspace to require a second approver, which it no longer does. Plan the " + noun
                    + " by hand instead.");
        }
    }
}
