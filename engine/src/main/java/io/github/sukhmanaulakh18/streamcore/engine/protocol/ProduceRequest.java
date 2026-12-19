package io.github.sukhmanaulakh18.streamcore.engine.protocol;

import java.util.List;

/** partition -1 lets the broker choose; then exactly one record is allowed. */
public record ProduceRequest(String topic, int partition, List<ProduceRecord> records) implements Request {
    @Override public ApiKey apiKey() { return ApiKey.PRODUCE; }
}
