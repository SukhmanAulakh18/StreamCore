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
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolChoiceAuto;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.BetaUserMessageParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
 */
final class AnthropicDiagnosisModel implements DiagnosisModel, AutoCloseable {

    static final String PROVIDER = "anthropic";
    private static final Logger log = LoggerFactory.getLogger(AnthropicDiagnosisModel.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StreamcoreProperties.Diagnostics.Model config;
    private final AnthropicClient client;

    private final Consumer<String> onUnknownTool;

    AnthropicDiagnosisModel(StreamcoreProperties.Diagnostics.Model config, String apiKey) {
        this(config, apiKey, name -> { });
    }

    /** {@code onUnknownTool} is told the name of every tool the model asks for that is not allowlisted. */
    AnthropicDiagnosisModel(
            StreamcoreProperties.Diagnostics.Model config, String apiKey, Consumer<String> onUnknownTool) {
        this.config = config;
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
        private String servedModel;
        private String stopReason;

        ModelResult result(ModelResult.Status status, Diagnosis diagnosis, String error) {
            String served = servedModel == null ? config.model() : servedModel;
            return new ModelResult(status, PROVIDER, served, served.equals(config.model()) ? null : config.model(),
                    turns, toolCalls, inputTokens, outputTokens, stopReason, diagnosis, error);
        }

        ModelResult failed(String reason) {
            return result(ModelResult.Status.FAILED, null, "model request failed (" + reason + ")");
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
            return run.failed(reason(e));
        }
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
                return run.failed("timed out");
            }
            run.turns++;
            BetaMessage message = client.beta().messages()
                    .create(request(history), RequestOptions.builder().timeout(remaining).build());
            run.servedModel = message.model().asString();
            run.inputTokens += message.usage().inputTokens();
            run.outputTokens += message.usage().outputTokens();
            BetaStopReason stop = message.stopReason().orElse(null);
            run.stopReason = stop == null ? null : stop.asString();
            for (BetaContentBlock block : message.content()) {
                block.toolUse().map(BetaToolUseBlock::name).filter(name -> !SnapshotTools.ALLOWED.contains(name))
                        .ifPresent(onUnknownTool);
            }
            if (BetaStopReason.SCHEMA_ENFORCEMENT_FAILED.equals(stop)) {
                // Discard the response and run none of its tool calls; send the same request once more.
                if (resent) {
                    return run.failed("answer did not match the schema");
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
                return run.result(ModelResult.Status.REFUSED, null, "the model declined to answer");
            } else if (BetaStopReason.MAX_TOKENS.equals(stop)) {
                return run.failed("answer cut off at max-tokens");
            } else if (BetaStopReason.END_TURN.equals(stop)) {
                String text = null;
                for (BetaContentBlock block : message.content()) {
                    text = block.text().map(t -> t.text()).orElse(text);
                }
                if (text == null) {
                    return run.failed("invalid response");
                }
                return run.result(ModelResult.Status.OK,
                        DiagnosisValidator.validate(JSON.readTree(text), snapshot), null);
            } else {
                return run.failed("unexpected stop reason");
            }
        }
        return run.failed("turn limit reached");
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
                .system(ModelPrompt.SYSTEM)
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

    private static BetaJsonOutputFormat.Schema answerSchema() {
        Map<String, Object> string = Map.of("type", "string");
        Map<String, Object> evidence = object(Map.of(
                "kind", Map.of("type", "string", "enum", List.of("topic", "partition", "group", "group-partition")),
                "topic", string,
                "partition", Map.of("type", "integer"),
                "group", string), List.of("kind"));
        Map<String, Object> hypothesis = object(Map.of(
                "cause", string,
                "category", Map.of("type", "string", "enum", CauseCategory.ALL),
                "confidence", Map.of("type", "string", "enum", List.of("low", "medium", "high")),
                "evidence", Map.of("type", "array", "items", evidence),
                "explanation", string), List.of("cause", "confidence", "evidence", "explanation"));
        Map<String, Object> answer = object(Map.of(
                "hypotheses", Map.of("type", "array", "items", hypothesis),
                "summary", string), List.of("hypotheses", "summary"));
        BetaJsonOutputFormat.Schema.Builder schema = BetaJsonOutputFormat.Schema.builder();
        answer.forEach((key, value) -> schema.putAdditionalProperty(key, JsonValue.from(value)));
        return schema.build();
    }

    private static Map<String, Object> object(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false);
    }
}
