package io.github.sukhmanaulakh18.streamcore.controlplane.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** The model path's span attributes as they leave the process. */
class ModelSpanExportTest {

    @Test
    void theGenAiSpanAttributesAreNotStrippedBeforeExport() {
        List<SpanData> exported = new ArrayList<>();
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("exporter", new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                exported.addAll(spans);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        });
        var exporters = new TelemetryPrivacy().spanExporters(beans.getBeanProvider(SpanExporter.class));
        List<String> names = List.of("gen_ai.operation.name", "gen_ai.provider.name", "gen_ai.request.model",
                "gen_ai.response.model", "gen_ai.response.finish_reasons", "gen_ai.usage.input_tokens",
                "gen_ai.usage.output_tokens", "gen_ai.usage.cache_creation.input_tokens",
                "gen_ai.usage.cache_read.input_tokens", "error.type");

        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporters.iterator().next())).build()) {
            var span = provider.get("test").spanBuilder("chat").startSpan();
            names.forEach(n -> span.setAttribute(n, "x"));
            span.setAttribute("gen_ai.input.messages", "a prompt");
            span.end();
        }

        assertThat(exported).singleElement().satisfies(s -> assertThat(s.getAttributes().asMap().keySet())
                .extracting(AttributeKey::getKey).containsExactlyInAnyOrderElementsOf(names));
    }
}
