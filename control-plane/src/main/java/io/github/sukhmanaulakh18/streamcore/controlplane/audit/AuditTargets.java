package io.github.sukhmanaulakh18.streamcore.controlplane.audit;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Turns the ids in audit targets into names, for reading only. Every lookup is bound to the workspace whose log is
 * being read, so an id that belongs to another workspace (or to nobody) gets no name (threat T-36).
 */
@Component
public class AuditTargets {

    static final String DELETED = "deleted";
    static final String NOT_A_MEMBER = "no longer a member";

    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private enum Kind { CLUSTER, REPLAY, LAB_RUN, REPORT, WEBHOOK, API_KEY, TOKEN, INVITE, GROUP, MEMBER }

    private final JdbcClient jdbc;

    public AuditTargets(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** (ref, name) for the refs of one kind that exist in the workspace. */
    private JdbcClient.StatementSpec lookup(Kind kind) {
        return switch (kind) {
            case CLUSTER -> jdbc.sql("select id::text, name from clusters where workspace_id = :ws and id::text in (:refs)");
            case REPLAY -> jdbc.sql("""
                    select id::text, (source->>'topic') || ' → ' || (target->>'topic') from replay_jobs
                    where workspace_id = :ws and id::text in (:refs)""");
            case LAB_RUN -> jdbc.sql("select id::text, experiment from lab_runs where workspace_id = :ws and id::text in (:refs)");
            case REPORT -> jdbc.sql("""
                    select r.id::text, 'report on ' || c.name from diagnostic_reports r
                    join clusters c on c.id = r.cluster_id and c.workspace_id = r.workspace_id
                    where r.workspace_id = :ws and r.id::text in (:refs)""");
            case WEBHOOK -> jdbc.sql("""
                    select id::text, name from webhook_endpoints
                    where workspace_id = :ws and id::text in (:refs)""");
            case API_KEY -> jdbc.sql("""
                    select 'sc_' || key_id, name from api_keys
                    where workspace_id = :ws and 'sc_' || key_id in (:refs)""");
            case TOKEN -> jdbc.sql("""
                    select 'sct_' || token_prefix, name from access_tokens
                    where workspace_id = :ws and 'sct_' || token_prefix in (:refs)""");
            case INVITE -> jdbc.sql("""
                    select id::text, role || ' invite' from invites
                    where workspace_id = :ws and id::text in (:refs)""");
            case GROUP -> jdbc.sql("""
                    select id::text, display_name from scim_groups
                    where workspace_id = :ws and id::text in (:refs)""");
            case MEMBER -> jdbc.sql("""
                    select u.id::text, u.email from memberships m join users u on u.id = m.user_id
                    where m.workspace_id = :ws and u.id::text in (:refs)""");
        };
    }

    /** Labels a page of events. Run inside {@code WorkspaceTx.inWorkspace}. */
    public List<AuditEvent> label(UUID workspaceId, List<AuditEvent> events) {
        Map<Kind, Set<String>> wanted = new HashMap<>();
        for (AuditEvent e : events) {
            Kind kind = kind(e.action(), e.target());
            if (kind != null) {
                wanted.computeIfAbsent(kind, k -> new HashSet<>()).add(e.target());
            }
        }
        Map<String, String> names = new HashMap<>();
        wanted.forEach((kind, refs) -> lookup(kind).param("ws", workspaceId).param("refs", refs)
                .query(rs -> {
                    names.put(kind + " " + rs.getString(1), rs.getString(2));
                }));
        return events.stream().map(e -> {
            Kind kind = kind(e.action(), e.target());
            if (kind == null) {
                return e;
            }
            String name = names.get(kind + " " + e.target());
            return e.withTargetLabel(name != null ? name : kind == Kind.MEMBER ? NOT_A_MEMBER : DELETED);
        }).toList();
    }

    /** Null when the target is absent or already readable (a topic, a slug, a tool name). */
    private static Kind kind(String action, String target) {
        if (target == null) {
            return null;
        }
        boolean id = UUID_TEXT.matcher(target).matches();
        if (action.startsWith("api_key.")) {
            return target.startsWith("sc_") ? Kind.API_KEY : null;
        }
        if (action.startsWith("access_token.")) {
            return target.startsWith("sct_") ? Kind.TOKEN : id ? Kind.MEMBER : null;
        }
        if (!id) {
            return null;
        }
        if (action.startsWith("member.") || action.startsWith("scim.user_") || action.equals("scim.role_changed")) {
            return Kind.MEMBER;
        }
        if (action.startsWith("scim.group_")) {
            return Kind.GROUP;
        }
        return switch (action.substring(0, action.indexOf('.') + 1)) {
            case "cluster." -> Kind.CLUSTER;
            case "replay." -> Kind.REPLAY;
            case "lab." -> Kind.LAB_RUN;
            case "diagnostics.", "diagnosis." -> Kind.REPORT;
            case "webhook." -> Kind.WEBHOOK;
            case "invite." -> Kind.INVITE;
            default -> null;
        };
    }
}
