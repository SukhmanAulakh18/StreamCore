package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The allowlisted tools. They read the given snapshot and findings and the bundled runbooks, and nothing else. */
final class SnapshotTools {

    static final String LIST_FINDINGS = "list_findings";
    static final String GET_TOPIC = "get_topic";
    static final String GET_GROUP = "get_group";
    static final String GET_RUNBOOK = "get_runbook";
    static final String NO_RUNBOOK = "no such runbook";
    static final String NOT_FOUND = "not in the snapshot";
    static final String UNKNOWN_TOOL = "unknown tool";
    static final Set<String> ALLOWED = Set.of(LIST_FINDINGS, GET_TOPIC, GET_GROUP, GET_RUNBOOK);
    private static final int MAX_PARTITIONS = 500;

    record Result(String content, boolean isError) {}

    private static final RunbookLibrary RUNBOOKS = RunbookLibrary.bundled();

    private final DiagnosticSnapshot snapshot;
    private final List<Finding> findings;

    SnapshotTools(DiagnosticSnapshot snapshot, List<Finding> findings) {
        this.snapshot = snapshot;
        this.findings = findings;
    }

    /** Errors are fixed text: they never echo a name or input the model sent. */
    Result run(String tool, Map<?, ?> input) {
        return switch (tool) {
            case LIST_FINDINGS -> ok(ModelPrompt.findingsData(findings));
            case GET_TOPIC -> snapshot.topics().stream().filter(t -> t.name().equals(input.get("topic"))).findFirst()
                    .map(t -> {
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("name", t.name());
                        data.put("dlq", t.dlq());
                        data.put("partitions", t.partitions().stream().limit(MAX_PARTITIONS).toList());
                        data.put("partitionsOmitted", Math.max(0, t.partitions().size() - MAX_PARTITIONS));
                        return ok(data);
                    }).orElseGet(() -> new Result(NOT_FOUND, true));
            case GET_GROUP -> snapshot.groups().stream().filter(g -> g.id().equals(input.get("group"))).findFirst()
                    .map(g -> {
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("id", g.id());
                        data.put("state1", g.state1());
                        data.put("state2", g.state2());
                        data.put("members", g.members());
                        data.put("partitions", g.partitions().stream().limit(MAX_PARTITIONS).toList());
                        data.put("partitionsOmitted", Math.max(0, g.partitions().size() - MAX_PARTITIONS));
                        return ok(data);
                    }).orElseGet(() -> new Result(NOT_FOUND, true));
            case GET_RUNBOOK -> {
                String text = RUNBOOKS.section(input.get("anchor"));
                yield text == null
                        ? new Result(NO_RUNBOOK, true)
                        : ok(Map.of("text", text));
            }
            default -> new Result(UNKNOWN_TOOL, true);
        };
    }

    private static Result ok(Object data) {
        return new Result(ModelPrompt.fence(data), false);
    }
}
