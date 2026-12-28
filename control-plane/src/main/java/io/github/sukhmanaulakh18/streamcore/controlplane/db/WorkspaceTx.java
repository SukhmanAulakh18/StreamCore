package io.github.sukhmanaulakh18.streamcore.controlplane.db;

import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every access to a table under row-level security (clusters, audit_events) goes through here: the transaction's
 * first statement sets {@code streamcore.workspace_id} (transaction-local), so the database only shows that
 * workspace's rows (ADR-0018). Without the setting the policies match nothing.
 */
@Component
public class WorkspaceTx {

    private final TransactionTemplate template;
    private final JdbcClient jdbc;

    public WorkspaceTx(PlatformTransactionManager transactionManager, JdbcClient jdbc) {
        this.template = new TransactionTemplate(transactionManager);
        this.jdbc = jdbc;
    }

    /** Runs {@code work} in a transaction scoped to one workspace. */
    public <T> T inWorkspace(UUID workspaceId, Supplier<T> work) {
        return template.execute(status -> {
            setWorkspace(jdbc, workspaceId);
            return work.get();
        });
    }

    public void inWorkspace(UUID workspaceId, Runnable work) {
        inWorkspace(workspaceId, () -> {
            work.run();
            return null;
        });
    }

    /** Runs {@code work} in a plain transaction, for tables that are not under row-level security. */
    public <T> T inTransaction(Supplier<T> work) {
        return template.execute(status -> work.get());
    }

    /**
     * Runs {@code work} in a transaction in which {@code replay_jobs} can be read across workspaces (select only; see V4).
     * Only the replay worker uses this, to find which job to claim or expire; it then works inside that job's workspace.
     */
    public <T> T asReplayWorker(Supplier<T> work) {
        return template.execute(status -> {
            jdbc.sql("select set_config('streamcore.replay_worker', 'on', true)").query((rs, i) -> 1).single();
            return work.get();
        });
    }

    /**
     * Runs {@code work} in a transaction in which {@code webhook_deliveries} can be read across workspaces (select only;
     * see V13). Only the webhook worker uses this, to find which workspaces have deliveries due.
     */
    public <T> T asWebhookWorker(Supplier<T> work) {
        return template.execute(status -> {
            jdbc.sql("select set_config('streamcore.webhook_worker', 'on', true)").query((rs, i) -> 1).single();
            return work.get();
        });
    }

    /** Sets the transaction-local workspace setting. Must run inside a transaction. */
    /** The lab's startup recovery: lets it select the runs a previous process left running, in every workspace. */
    public <T> T asLabRecovery(Supplier<T> work) {
        return template.execute(status -> {
            jdbc.sql("select set_config('streamcore.lab_recovery', 'on', true)").query((rs, i) -> 1).single();
            return work.get();
        });
    }

    public static void setWorkspace(JdbcClient jdbc, UUID workspaceId) {
        jdbc.sql("select set_config('streamcore.workspace_id', :ws, true)")
                .param("ws", workspaceId.toString()).query((rs, i) -> 1).single();
    }
}
