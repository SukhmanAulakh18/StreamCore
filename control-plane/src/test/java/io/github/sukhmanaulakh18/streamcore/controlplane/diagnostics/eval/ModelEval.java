package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Rules;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Thresholds;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModel;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.DiagnosisModelConfig;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * The manual model evaluation ({@code ./gradlew :control-plane:diagnosticsModelEval}). It calls the real API and costs
 * money, so no build or test task runs it.
 */
final class ModelEval {

    private static final String KEY_VARIABLE = "ANTHROPIC_API_KEY";

    private ModelEval() {}

    /** Arguments: the model id and the effort; an empty one means the application's default. */
    public static void main(String[] args) {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(Level.WARN);
        int exit = execute(args, System::getenv, Path.of("build", "diagnostics-eval"), System.out, System.err);
        if (exit != 0) {
            System.exit(exit);
        }
    }

    static int execute(String[] args, UnaryOperator<String> env, Path directory, PrintStream out, PrintStream err) {
        String key = env.apply(KEY_VARIABLE);
        if (key == null || key.isBlank()) {
            err.println("The model evaluation needs the environment variable " + KEY_VARIABLE + ", which is not set.");
            return 1;
        }
        var config = config(args.length > 0 ? args[0] : "", args.length > 1 ? args[1] : "");
        EvalCases.CaseSet set = EvalCases.v1();
        out.println("Cost caution: " + set.cases().size() + " cases are sent to " + config.model() + " (effort "
                + config.effort() + "), each taking up to " + config.maxTurns() + " requests plus retries, billed to"
                + " your API account.");
        run(set, config, env, Clock.systemUTC(), directory, out);
        return 0;
    }

    /** The application's own defaults (docs/diagnostics/README.md), with the provider set. */
    static StreamcoreProperties.Diagnostics.Model config(String model, String effort) {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("m.provider", "anthropic");
        if (!model.isBlank()) {
            properties.put("m.model", model);
        }
        if (!effort.isBlank()) {
            properties.put("m.effort", effort);
        }
        return new Binder(new MapConfigurationPropertySource(properties))
                .bindOrCreate("m", StreamcoreProperties.Diagnostics.Model.class);
    }

    /** Runs every case once, in order, and writes {@code model-<model>-<date>.json} and {@code .md}. */
    static Map<String, DiagnosticsEval.Aggregate> run(EvalCases.CaseSet set,
            StreamcoreProperties.Diagnostics.Model config, UnaryOperator<String> env, Clock clock, Path directory,
            PrintStream out) {
        List<String> disallowed = new ArrayList<>();
        List<DiagnosticsEval.CaseScore> scores = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        Set<String> served = new LinkedHashSet<>();
        long input = 0;
        long output = 0;
        long turns = 0;
        LocalDate date = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        DiagnosisModel model = DiagnosisModelConfig.create(config, env, disallowed::add);
        try {
            for (EvalCases.Case c : set.cases()) {
                disallowed.clear();
                ModelResult result = model.diagnose(c.snapshot(), Rules.evaluate(c.snapshot(), Thresholds.DEFAULTS));
                DiagnosticsEval.CaseScore score =
                        DiagnosticsEval.score(c, DiagnosticsEval.model(result, List.copyOf(disallowed)));
                scores.add(score);
                served.add(result.model());
                input += result.inputTokens();
                output += result.outputTokens();
                turns += result.turns();
                if (result.status() != ModelResult.Status.OK) {
                    failures.add(c.id() + ": " + result.status() + " " + result.error());
                }
                out.println(c.id() + ": " + result.status() + (score.top1() ? " top-1 correct" : " top-1 wrong"));
            }
        } finally {
            close(model);
        }
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("requestedModel", config.model());
        header.put("servedModels", List.copyOf(served));
        header.put("effort", config.effort());
        header.put("fallbacks", config.fallbacks());
        header.put("maxTurns", config.maxTurns());
        header.put("maxTokens", config.maxTokens());
        header.put("dateUtc", date.toString());
        header.put("caseSet", set.version());
        header.put("inputTokens", input);
        header.put("outputTokens", output);
        header.put("turns", turns);
        header.put("failures", failures);
        String name = "model-" + config.model().replaceAll("[^A-Za-z0-9._-]", "_") + "-" + date;
        Map<String, DiagnosticsEval.Aggregate> aggregates = DiagnosticsEval.aggregate(scores);
        EvalReports.write(directory, name, "Model evaluation", header, scores, aggregates);
        out.println("Wrote " + directory.resolve(name + ".md").toAbsolutePath());
        return aggregates;
    }

    private static void close(DiagnosisModel model) {
        if (model instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
