package io.github.sukhmanaulakh18.streamcore.controlplane.observability;

import io.micrometer.core.instrument.config.MeterFilter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SpanExporters;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Keeps free text out of telemetry (ADR-0024, threat T-3). Exported spans keep only the allowlisted attributes, so the
 * request path ({@code http.url}, which carries topic names, group ids and invite tokens) is dropped; the route
 * template stays. Span events (exception messages and stack traces) and status descriptions are dropped too.
 */
@Configuration(proxyBeanMethods = false)
class TelemetryPrivacy {

    static final Set<String> SPAN_ATTRIBUTES = Set.of("method", "status", "outcome", "uri", "exception", "error",
            "code.function", "code.namespace", "error.type",
            // A diagnosis model request: model ids, a stop reason and token counts.
            "gen_ai.operation.name", "gen_ai.provider.name", "gen_ai.request.model", "gen_ai.response.model",
            "gen_ai.response.finish_reasons", "gen_ai.usage.input_tokens", "gen_ai.usage.output_tokens",
            "gen_ai.usage.cache_creation.input_tokens", "gen_ai.usage.cache_read.input_tokens");
    private static final Set<String> METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    @Bean
    SpanExporters spanExporters(ObjectProvider<SpanExporter> exporters) {
        List<SpanExporter> sanitised = exporters.orderedStream().<SpanExporter>map(Sanitising::new).toList();
        return SpanExporters.of(sanitised);
    }

    /** A made-up request method must not create a new time series. */
    @Bean
    MeterFilter knownHttpMethods() {
        return MeterFilter.replaceTagValues("method", m -> METHODS.contains(m) ? m : "OTHER");
    }

    private record Sanitising(SpanExporter delegate) implements SpanExporter {

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return delegate.export(spans.stream().<SpanData>map(Sanitised::new).toList());
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }

    private static final class Sanitised extends DelegatingSpanData {

        private final Attributes attributes;

        Sanitised(SpanData span) {
            super(span);
            AttributesBuilder kept = Attributes.builder();
            for (Map.Entry<AttributeKey<?>, Object> e : span.getAttributes().asMap().entrySet()) {
                if (SPAN_ATTRIBUTES.contains(e.getKey().getKey())) {
                    put(kept, e.getKey(), e.getValue());
                }
            }
            this.attributes = kept.build();
        }

        @SuppressWarnings("unchecked")
        private static <T> void put(AttributesBuilder builder, AttributeKey<T> key, Object value) {
            builder.put(key, (T) value);
        }

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        @Override
        public int getTotalAttributeCount() {
            return attributes.size();
        }

        @Override
        public List<EventData> getEvents() {
            return List.of();
        }

        @Override
        public int getTotalRecordedEvents() {
            return 0;
        }

        @Override
        public StatusData getStatus() {
            return StatusData.create(super.getStatus().getStatusCode(), "");
        }
    }
}
