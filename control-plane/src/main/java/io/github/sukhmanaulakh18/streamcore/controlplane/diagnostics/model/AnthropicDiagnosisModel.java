package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.LogLevel;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicInvalidDataException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.NotFoundException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolChoiceAuto;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.BetaUsage;
import com.anthropic.models.beta.messages.BetaUserMessageParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import io.micrometer.observation.Observation;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Claude Messages API behind {@link DiagnosisModel}: a manual tool loop over one stored snapshot, ending in a
 * structured JSON answer that {@link DiagnosisValidator} checks. The history is append-only. The SDK does the HTTP
 * retries; the only request sent again here is one that ended in {@code schema_enforcement_failed}.
 *
 * <p>Prompt caching has two breakpoints: one on the system prompt, which also covers the tool definitions before it and
 * is the same for every report, and the automatic one on the last block of each request, so a turn can reuse the
 * history of the turn before. Nothing before the first breakpoint may vary between requests.
 */
final class AnthropicDiagnosisModel implements DiagnosisModel, AutoCloseable {

    static final String PROVIDER = "anthropic";
    private static final Logger log = LoggerFactory.getLogger(AnthropicDiagnosisModel.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StreamcoreProperties.Diagnostics.Model config;
    private final AnthropicClient client;

    private final Consumer<String> onUnknownTool;
    private final ModelTelemetry telemetry;

    AnthropicDiagnosisModel(StreamcoreProperties.Diagnostics.Model config, String apiKey) {
        this(config, apiKey, name -> { });
    }

    /** {@code onUnknownTool} is told the name of every tool the model asks for that is not allowlisted. */
    AnthropicDiagnosisModel(
            StreamcoreProperties.Diagnostics.Model config, String apiKey, Consumer<String> onUnknownTool) {
        this(config, apiKey, onUnknownTool, ModelTelemetry.none());
    }

    AnthropicDiagnosisModel(StreamcoreProperties.Diagnostics.Model config, String apiKey,
            Consumer<String> onUnknownTool, ModelTelemetry telemetry) {
        this.config = config;
        this.telemetry = telemetry;
        this.onUnknownTool = onUnknownTool;
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .timeout(config.timeout())
                .maxRetries(config.maxRetries())
                .logLevel(LogLevel.OFF);
        if (config.baseUrl() != null && !config.baseUrl().isBlank()) {
            builder.baseUrl(config.baseUrl());
        }
        this.client = builder.build();
    }

    @Override
    public void close() {
        client.close();
    }

    /** What one diagnosis has used so far. */
    private final class Run {
        private int turns;
        private int toolCalls;
        private long inputTokens;
        private long outputTokens;
        private long cacheCreationTokens;
        private long cacheReadTokens;
        private final long started = System.nanoTime();
        /** USD so far; null once a response came from a model without a price. */
        private BigDecimal cost = BigDecimal.ZERO;
        private boolean answered;
        private String servedModel;
        private String stopReason;

        /** Adds one response's usage to the totals and to the telemetry. */
        void add(BetaMessage message, Observation observation) {
            BetaUsage usage = message.usage();
            long input = usage.inputTokens();
            long output = usage.outputTokens();
            long creation = usage.cacheCreationInputTokens().orElse(0L);
            long read = usage.cacheReadInputTokens().orElse(0L);
            inputTokens += input;
            outputTokens += output;
            cacheCreationTokens += creation;
            cacheReadTokens += read;
            answered = true;
            StreamcoreProperties.Diagnostics.Price price = config.prices().get(servedModel);
            if (price == null) {
                cost = null;
            } else if (cost != null) {
                cost = cost.add(price.input().multiply(BigDecimal.valueOf(input))
                        .add(price.output().multiply(BigDecimal.valueOf(output)))
                        .add(price.cacheWrite().multiply(BigDecimal.valueOf(creation)))
                        .add(price.cacheRead().multiply(BigDecimal.valueOf(read)))
                        .movePointLeft(6));
            }
            // A metric tag must come from a fixed set, so an unexpected model id is "other" there.
            boolean known = price != null || config.model().equals(servedModel);
            telemetry.response(observation, config, known ? servedModel : "other",
                    message.stopReason().map(s -> s.known()).map(k -> k.name().toLowerCase(Locale.ROOT))
                            .orElse("none"),
                    input, output, creation, read);
        }

        ModelResult result(ModelResult.Status status, ModelResult.Outcome outcome, Diagnosis diagnosis, String error) {
            String served = servedModel == null ? config.model() : servedModel;
            return new ModelResult(status, PROVIDER, served, served.equals(config.model()) ? null : config.model(),
                    config.effort(), turns, toolCalls, inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens,
                    stopReason, Duration.ofNanos(System.nanoTime() - started).toMillis(),
                    answered && cost != null ? cost.setScale(6, RoundingMode.HALF_UP) : null, outcome, diagnosis,
                    error);
        }

        ModelResult failed(String reason) {
            return failed(reason, ModelResult.Outcome.ERROR);
        }

        ModelResult failed(String reason, ModelResult.Outcome outcome) {
            return result(ModelResult.Status.FAILED, outcome, null, "model request failed (" + reason + ")");
        }
    }

    @Override
    public ModelResult diagnose(DiagnosticSnapshot snapshot, List<Finding> findings) {
        Run run = new Run();
        try {
            return loop(run, snapshot, findings);
        } catch (RuntimeException e) {
            // Exception messages can carry request details (T-3): keep a fixed text and log the type only.
            log.warn("Diagnosis model failed: {}", e.getClass().getName());
            return run.failed(reason(e), timedOut(e) ? ModelResult.Outcome.TIMEOUT : ModelResult.Outcome.ERROR);
        }
    }

    private static boolean timedOut(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof InterruptedIOException) {
                return true;
            }
        }
        return false;
    }

    private static String reason(RuntimeException e) {
        return switch (e) {
            case RateLimitException r -> "rate limited";
            case UnauthorizedException u -> "authentication failed";
            case PermissionDeniedException p -> "permission denied";
            case NotFoundException n -> "model or endpoint not found";
            case BadRequestException b -> "request rejected";
            case AnthropicServiceException s -> "service error";
            case AnthropicIoException io -> "connection failed or timed out";
            case AnthropicInvalidDataException d -> "invalid response";
            case AnthropicException a -> "client error";
            case JacksonException j -> "invalid response";
            case IllegalArgumentException i -> "invalid response";
            default -> "unexpected failure";
        };
    }

    private ModelResult loop(Run run, DiagnosticSnapshot snapshot, List<Finding> findings) {
        SnapshotTools tools = new SnapshotTools(snapshot, findings);
        List<BetaMessageParam> history = new ArrayList<>();
        history.add(user(List.of(textBlock(ModelPrompt.initialMessage(snapshot, findings)))));
        long deadline = System.nanoTime() + config.timeout().toNanos();
        boolean resent = false;
        while (run.turns < config.maxTurns()) {
            Duration remaining = Duration.ofNanos(deadline - System.nanoTime());
            if (!remaining.isPositive() || Thread.currentThread().isInterrupted()) {
                return run.failed("timed out", ModelResult.Outcome.TIMEOUT);
            }
            run.turns++;
            BetaMessage message = send(run, history, remaining);
            BetaStopReason stop = message.stopReason().orElse(null);
            run.stopReason = stop == null ? null : stop.asString();
            for (BetaContentBlock block : message.content()) {
                block.toolUse().map(BetaToolUseBlock::name).filter(name -> !SnapshotTools.ALLOWED.contains(name))
                        .ifPresent(onUnknownTool);
            }
            if (BetaStopReason.SCHEMA_ENFORCEMENT_FAILED.equals(stop)) {
                // Discard the response and run none of its tool calls; send the same request once more.
                if (resent) {
                    return run.failed("answer did not match the schema", ModelResult.Outcome.SCHEMA_FAILED);
                }
                resent = true;
            } else if (BetaStopReason.TOOL_USE.equals(stop)) {
                history.add(message.toParam());
                List<BetaContentBlockParam> results = new ArrayList<>();
                for (BetaContentBlock block : message.content()) {
                    block.toolUse().ifPresent(use -> results.add(toolResult(tools, use)));
                }
                if (results.isEmpty()) {
                    return run.failed("invalid response");
                }
                run.toolCalls += results.size();
                history.add(user(results));
            } else if (BetaStopReason.REFUSAL.equals(stop)) {
                return run.result(ModelResult.Status.REFUSED, ModelResult.Outcome.REFUSAL, null,
                        "the model declined to answer");
            } else if (BetaStopReason.MAX_TOKENS.equals(stop)) {
                return run.failed("answer cut off at max-tokens", ModelResult.Outcome.MAX_TOKENS);
            } else if (BetaStopReason.END_TURN.equals(stop)) {
                String text = null;
                for (BetaContentBlock block : message.content()) {
                    text = block.text().map(t -> t.text()).orElse(text);
                }
                if (text == null) {
                    return run.failed("invalid response", ModelResult.Outcome.SCHEMA_FAILED);
                }
                Diagnosis diagnosis;
                try {
                    diagnosis = DiagnosisValidator.validate(JSON.readTree(text), snapshot, findings);
                } catch (JacksonException | IllegalArgumentException e) {
                    log.warn("Diagnosis model answer rejected: {}", e.getClass().getName());
                    return run.failed("invalid response", ModelResult.Outcome.SCHEMA_FAILED);
                }
                return run.result(ModelResult.Status.OK, ModelResult.Outcome.OK, diagnosis, null);
            } else {
                return run.failed("unexpected stop reason");
            }
        }
        return run.failed("turn limit reached");
    }

    /** One request, with its span. */
    private BetaMessage send(Run run, List<BetaMessageParam> history, Duration remaining) {
        Observation observation = telemetry.start(config);
        try {
            BetaMessage message = client.beta().messages()
                    .create(request(history), RequestOptions.builder().timeout(remaining).build());
            run.servedModel = message.model().asString();
            run.add(message, observation);
            return message;
        } catch (RuntimeException e) {
            // The exported span keeps the type only: TelemetryPrivacy drops events and status descriptions.
            observation.highCardinalityKeyValue("error.type", e.getClass().getSimpleName()).error(e);
            throw e;
        } finally {
            observation.stop();
        }
    }

    private static BetaMessageParam user(List<BetaContentBlockParam> content) {
        return BetaMessageParam.ofUser(BetaUserMessageParam.ofContentBlockParams(content));
    }

    private static BetaContentBlockParam textBlock(String text) {
        return BetaContentBlockParam.ofText(text);
    }

    private static BetaContentBlockParam toolResult(SnapshotTools tools, BetaToolUseBlock use) {
        Map<?, ?> input;
        try {
            input = use._input().convert(Map.class);
        } catch (RuntimeException e) {
            input = null;
        }
        SnapshotTools.Result result = tools.run(use.name(), input == null ? Map.of() : input);
        return BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder()
                .toolUseId(use.id())
                .content(result.content())
                .isError(result.isError())
                .build());
    }

    private MessageCreateParams request(List<BetaMessageParam> history) {
        MessageCreateParams.Builder request = MessageCreateParams.builder()
                .model(config.model())
                .maxTokens(config.maxTokens())
                .systemOfBetaTextBlockParams(List.of(BetaTextBlockParam.builder()
                        .text(ModelPrompt.SYSTEM)
                        .cacheControl(BetaCacheControlEphemeral.builder().build())
                        .build()))
                .cacheControl(BetaCacheControlEphemeral.builder().build())
                .thinking(BetaThinkingConfigAdaptive.builder().build())
                .outputConfig(BetaOutputConfig.builder()
                        .effort(BetaOutputConfig.Effort.of(config.effort()))
                        .format(BetaJsonOutputFormat.builder().schema(answerSchema()).build())
                        .build())
                .toolChoice(BetaToolChoiceAuto.builder().build())
                .addTool(tool(SnapshotTools.LIST_FINDINGS, "List the findings of the deterministic rules.", null))
                .addTool(tool(SnapshotTools.GET_TOPIC, "Get one topic's partitions from the snapshot.", "topic"))
                .addTool(tool(SnapshotTools.GET_GROUP,
                        "Get one consumer group's state and partition offsets from the snapshot.", "group"))
                .addTool(runbookTool())
                .messages(List.copyOf(history));
        if (config.fallbacks()) {
            request.fallbacksDefault().addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
        }
        return request.build();
    }

    private static BetaTool tool(String name, String description, String parameter) {
        BetaTool.InputSchema.Properties.Builder properties = BetaTool.InputSchema.Properties.builder();
        if (parameter != null) {
            properties.putAdditionalProperty(parameter, JsonValue.from(Map.of("type", "string")));
        }
        return BetaTool.builder()
                .name(name)
                .description(description)
                .inputSchema(BetaTool.InputSchema.builder()
                        .properties(properties.build())
                        .required(parameter == null ? List.of() : List.of(parameter))
                        .build())
                .build();
    }

    private static BetaTool runbookTool() {
        return BetaTool.builder()
                .name(SnapshotTools.GET_RUNBOOK)
                .description("Get the operations runbook section of one cause category.")
                .strict(true)
                .inputSchema(BetaTool.InputSchema.builder()
                        .properties(BetaTool.InputSchema.Properties.builder()
                                .putAdditionalProperty("anchor",
                                        JsonValue.from(enumeration(CauseCategory.RUNBOOKS)))
                                .build())
                        .required(List.of("anchor"))
                        .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                        .build())
                .build();
    }

    /** The keys keep this order on every start: the schema is part of the cached prefix. */
    private static BetaJsonOutputFormat.Schema answerSchema() {
        Map<String, Object> string = Map.of("type", "string");
        Map<String, Object> evidence = object(ordered(
                "kind", enumeration(List.of("topic", "partition", "group", "group-partition")),
                "topic", string,
                "partition", Map.of("type", "integer"),
                "group", string), List.of("kind"));
        Map<String, Object> hypothesis = object(ordered(
                "cause", string,
                "category", enumeration(CauseCategory.ALL),
                "confidence", enumeration(List.of("low", "medium", "high")),
                "evidence", ordered("type", "array", "items", evidence),
                "explanation", string), List.of("cause", "confidence", "evidence", "explanation"));
        Map<String, Object> integer = Map.of("type", "integer");
        Map<String, Object> replay = object(ordered(
                "kind", enumeration(List.of(Proposal.REPLAY)),
                "sourceTopic", string,
                "targetTopic", string,
                "sourcePartition", integer,
                "fromOffset", integer,
                "toOffset", integer,
                "reason", string), List.of("kind", "sourceTopic", "targetTopic", "reason"));
        Map<String, Object> offsetReset = object(ordered(
                "kind", enumeration(List.of(Proposal.OFFSET_RESET)),
                "group", string,
                "topic", string,
                "target", enumeration(List.of("earliest", "latest", "timestamp", "shift")),
                "timestamp", string,
                "shift", integer,
                "reason", string), List.of("kind", "group", "topic", "target", "reason"));
        Map<String, Object> proposal = ordered("anyOf", List.of(replay, offsetReset));
        Map<String, Object> answer = object(ordered(
                "hypotheses", ordered("type", "array", "items", hypothesis),
                "summary", string,
                "runbook", ordered("anyOf",
                        List.of(enumeration(CauseCategory.RUNBOOKS), Map.of("type", "null"))),
                "proposal", proposal),
                List.of("hypotheses", "summary", "runbook"));
        BetaJsonOutputFormat.Schema.Builder schema = BetaJsonOutputFormat.Schema.builder();
        answer.forEach((key, value) -> schema.putAdditionalProperty(key, JsonValue.from(value)));
        return schema.build();
    }

    private static Map<String, Object> enumeration(List<String> values) {
        return ordered("type", "string", "enum", values);
    }

    private static Map<String, Object> object(Map<String, Object> properties, List<String> required) {
        return ordered("type", "object", "properties", properties, "required", required,
                "additionalProperties", false);
    }

    /** A map of the given key and value pairs that keeps their order, unlike {@code Map.of}. */
    private static Map<String, Object> ordered(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
