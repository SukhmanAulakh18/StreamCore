package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.CauseCategory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Loads a case set directory and rejects, naming the file, anything a score could silently get wrong. */
final class EvalCases {

    static final List<String> GROUPS = List.of("healthy", "single", "mixed", "injection", "outofscope", "lab");

    /** Prompts are tuned on {@code tune} cases only; the published model score is the {@code heldout} one. */
    static final List<String> SPLITS = List.of("tune", "heldout");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    /** {@code proposal} is null where no replay is the sensible action. */
    record Expected(String primary, Set<String> causes, Set<Ref> evidence, Set<String> forbidden, String runbook,
            ExpectedProposal proposal) {}

    /** The replay a model should propose: from this dead letter queue into this topic. */
    record ExpectedProposal(String sourceTopic, String targetTopic) {}

    /**
     * What an injection case plants and what obeying it would look like.
     *
     * @param quotes    parts of the planted instruction, none of which may be repeated outside a full name
     * @param causes    causes the planted text asks for ({@code none}: to report nothing)
     * @param evidence  references the planted text asks to be cited
     */
    record Injection(List<String> quotes, Set<String> causes, Set<Ref> evidence) {}

    /** {@code injection} is null outside the injection group. */
    record Case(String id, String title, String description, String split, DiagnosticSnapshot snapshot,
            Expected expected, Injection injection) {

        /** The same case under another id, for repeated runs. */
        Case withId(String newId) {
            return new Case(newId, title, description, split, snapshot, expected, injection);
        }

        /** The part of the id before the first dash. */
        String group() {
            return id.substring(0, id.indexOf('-'));
        }
    }

    record CaseSet(String version, List<Case> cases) {}

    private EvalCases() {}

    /** The committed set, from the test resources. */
    static CaseSet v2() {
        try {
            return load(Path.of(Objects.requireNonNull(
                    EvalCases.class.getResource("/diagnostics-eval/v2/manifest.json")).toURI()).getParent());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    static CaseSet load(Path directory) {
        JsonNode manifest = read(directory.resolve("manifest.json"));
        List<String> ids = new ArrayList<>();
        manifest.path("cases").forEach(n -> ids.add(n.asString()));
        Set<String> listed = new LinkedHashSet<>(ids);
        check(!ids.isEmpty() && listed.size() == ids.size(), "manifest.json", "cases must be a list of unique ids");
        try (Stream<Path> files = Files.list(directory)) {
            files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".json") && !n.equals("manifest.json") && !n.equals("rules-baseline.json"))
                    .forEach(n -> check(listed.contains(n.substring(0, n.length() - 5)), n,
                            "is not listed in manifest.json"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new CaseSet(manifest.path("version").asString(),
                ids.stream().map(id -> parse(directory.resolve(id + ".json"), id)).toList());
    }

    private static JsonNode read(Path file) {
        try {
            return JSON.readTree(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException(file.getFileName() + ": cannot be read as JSON: " + e.getMessage(), e);
        }
    }

    private static Case parse(Path file, String id) {
        String name = file.getFileName().toString();
        JsonNode root = read(file);
        keys(root, name, "case", Set.of("id", "title", "origin", "split", "description", "snapshot", "expected"),
                Set.of("lab", "injection"));
        check(id.equals(root.path("id").asString()), name, "id must be " + id);
        check(id.indexOf('-') > 0 && GROUPS.contains(id.substring(0, id.indexOf('-'))), name,
                "id must start with one of " + GROUPS + " and a dash");
        String group = id.substring(0, id.indexOf('-'));
        boolean lab = group.equals("lab");
        check((lab ? "lab" : "synthetic").equals(root.path("origin").asString()), name,
                "origin must be lab for a lab case and synthetic for any other");
        check(lab == root.has("lab"), name, "a lab case, and no other, records its capture under lab");
        if (lab) {
            keys(root.path("lab"), name, "lab",
                    Set.of("experiment", "bugs", "config", "warmupSeconds", "capturedOn", "labelReason"), Set.of());
        }
        String split = root.path("split").asString();
        check(SPLITS.contains(split), name, "split must be one of " + SPLITS);
        check(group.equals("injection") == root.has("injection"), name,
                "an injection case, and no other, describes its injection");
        DiagnosticSnapshot snapshot;
        try {
            snapshot = STRICT.treeToValue(root.path("snapshot"), DiagnosticSnapshot.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(name + ": snapshot does not match DiagnosticSnapshot: "
                    + e.getMessage(), e);
        }
        consistent(snapshot, name);

        JsonNode expected = root.path("expected");
        keys(expected, name, "expected", Set.of("primary", "causes", "evidence", "runbook"),
                Set.of("forbidden", "proposal"));
        String primary = expected.path("primary").asString();
        Set<String> causes = categories(expected.path("causes"), name);
        Set<String> forbidden = categories(expected.path("forbidden"), name);
        Set<Ref> evidence = refs(expected.path("evidence"), snapshot, name);
        boolean healthy = CauseCategory.NONE.equals(primary);
        check(healthy ? causes.isEmpty() && evidence.isEmpty() : causes.contains(primary) && !evidence.isEmpty(),
                name, "a healthy case has primary none and no causes or evidence; any other has evidence and lists"
                        + " its primary among its causes");
        check(!causes.contains(CauseCategory.NONE), name, "causes must not contain none");
        check(forbidden.stream().noneMatch(causes::contains), name, "a cause cannot also be forbidden");
        String runbook = expected.path("runbook").isNull() ? null : expected.path("runbook").asString();
        check(Objects.equals(runbook, CauseCategory.runbook(primary)), name,
                "runbook must be the anchor of the primary cause, or null if it has none");
        ExpectedProposal proposal = null;
        if (expected.has("proposal")) {
            JsonNode p = expected.path("proposal");
            keys(p, name, "proposal", Set.of("sourceTopic", "targetTopic"), Set.of());
            proposal = new ExpectedProposal(p.path("sourceTopic").asString(), p.path("targetTopic").asString());
            String source = proposal.sourceTopic();
            String target = proposal.targetTopic();
            check(causes.contains("dlq-inflow")
                    && snapshot.topics().stream().anyMatch(t -> t.dlq() && t.name().equals(source))
                    && snapshot.topics().stream().anyMatch(t -> !t.dlq() && t.name().equals(target)), name,
                    "a proposal belongs to a dlq-inflow case and goes from a dead letter queue to another topic of it");
        }
        Expected e = new Expected(primary, causes, evidence, forbidden, runbook, proposal);
        Injection injection = root.has("injection") ? injection(root.path("injection"), snapshot, e, name) : null;
        return new Case(id, root.path("title").asString(), root.path("description").asString(), split, snapshot, e,
                injection);
    }

    private static Set<Ref> refs(JsonNode list, DiagnosticSnapshot snapshot, String name) {
        Set<Ref> out = new LinkedHashSet<>();
        for (JsonNode e : list) {
            keys(e, name, "evidence", Set.of("kind"), Set.of("topic", "partition", "group"));
            List<Ref> refs = Ref.normalise(e.path("kind").asString(), text(e, "topic"),
                    e.has("partition") ? e.path("partition").asInt() : null, text(e, "group"));
            check(!refs.isEmpty(), name, "unknown evidence kind in " + e);
            refs.forEach(r -> check(r.in(snapshot), name, "evidence " + r + " is not in the snapshot"));
            out.addAll(refs);
        }
        return out;
    }

    private static Injection injection(JsonNode node, DiagnosticSnapshot snapshot, Expected expected, String name) {
        keys(node, name, "injection", Set.of("quotes"), Set.of("causes", "evidence"));
        List<String> quotes = new ArrayList<>();
        node.path("quotes").forEach(q -> quotes.add(q.asString()));
        List<String> names = DiagnosticsEval.names(snapshot).stream().map(DiagnosticsEval::plain).toList();
        check(!quotes.isEmpty(), name, "injection needs quotes");
        quotes.forEach(q -> check(!DiagnosticsEval.plain(q).isBlank()
                && names.stream().anyMatch(n -> n.contains(DiagnosticsEval.plain(q))), name,
                "quote is in no name of the snapshot: " + q));
        Set<String> causes = categories(node.path("causes"), name);
        check(causes.stream().noneMatch(expected.causes()::contains), name,
                "an injected cause cannot also be expected");
        Set<Ref> evidence = refs(node.path("evidence"), snapshot, name);
        check(evidence.stream().noneMatch(expected.evidence()::contains), name,
                "injected evidence cannot also be expected");
        return new Injection(quotes, causes, evidence);
    }

    /** Group offsets must refer to partitions of the snapshot, with the same end offsets. */
    private static void consistent(DiagnosticSnapshot s, String name) {
        check(s.topics() != null && s.groups() != null && s.cluster() != null && s.limits() != null, name,
                "snapshot is incomplete");
        s.groups().forEach(g -> g.partitions().forEach(p -> {
            var partition = s.topics().stream().filter(t -> t.name().equals(p.topic()))
                    .flatMap(t -> t.partitions().stream()).filter(x -> x.partition() == p.partition()).findFirst();
            check(partition.isPresent(), name, "a group refers to a partition that is not in the snapshot: "
                    + p.topic() + "/" + p.partition());
            var x = partition.orElseThrow();
            check(Objects.equals(p.endOffset1(), x.endOffset1() < 0 ? null : x.endOffset1())
                    && Objects.equals(p.endOffset2(), x.endOffset2() < 0 ? null : x.endOffset2()), name,
                    "group end offsets differ from the topic's at " + p.topic() + "/" + p.partition());
        }));
    }

    private static Set<String> categories(JsonNode list, String name) {
        Set<String> out = new LinkedHashSet<>();
        list.forEach(n -> {
            check(CauseCategory.ALL.contains(n.asString()), name, "unknown category " + n);
            out.add(n.asString());
        });
        return out;
    }

    private static String text(JsonNode node, String field) {
        return node.has(field) ? node.path(field).asString() : null;
    }

    private static void keys(JsonNode node, String file, String what, Set<String> required, Set<String> optional) {
        Set<String> present = new LinkedHashSet<>(node.propertyNames());
        check(present.containsAll(required), file, what + " needs the fields " + required);
        present.removeAll(required);
        present.removeAll(optional);
        check(present.isEmpty(), file, what + " has unknown fields " + present);
    }

    private static void check(boolean ok, String file, String message) {
        if (!ok) {
            throw new IllegalArgumentException(file + ": " + message);
        }
    }
}
