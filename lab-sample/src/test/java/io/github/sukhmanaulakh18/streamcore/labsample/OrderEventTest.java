package io.github.sukhmanaulakh18.streamcore.labsample;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class OrderEventTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void roundTripsAValidEvent() throws Exception {
        OrderEvent e = OrderEvent.create("duplicate", "k1", 7, "sku-3", 2, 123);
        assertThat(OrderEvent.parse(b(e.toJson()))).isEqualTo(e);
    }

    @Test
    void checksumIsCrc32cOfTheFieldsAsEightHexDigits() {
        assertThat(OrderEvent.checksum("e", "k", 1, "s", 2)).matches("[0-9a-f]{8}");
        assertThat(OrderEvent.checksum("e", "k", 1, "s", 2)).isEqualTo(OrderEvent.checksum("e", "k", 1, "s", 2));
        assertThat(OrderEvent.checksum("e", "k", 1, "s", 2)).isNotEqualTo(OrderEvent.checksum("e", "k", 2, "s", 2));
    }

    @Test
    void rejectsMalformedMissingWrongTypeAndTamperedPayloads() {
        assertThatThrownBy(() -> OrderEvent.parse(b("{\"experimentId\":"))).hasMessage("malformed_json");
        assertThatThrownBy(() -> OrderEvent.parse(b("[1]"))).hasMessage("not_an_object");
        assertThatThrownBy(() -> OrderEvent.parse(b("{}"))).hasMessageStartingWith("missing_field");
        String ok = OrderEvent.create("e", "k", 1, "s", 1, 0).toJson();
        assertThatThrownBy(() -> OrderEvent.parse(b(ok.replace("\"seq\":1", "\"seq\":\"1\""))))
                .hasMessage("wrong_type:seq");
        assertThatThrownBy(() -> OrderEvent.parse(b(ok.replace("\"seq\":1", "\"seq\":2"))))
                .hasMessage("checksum_mismatch");
    }

    @Test
    void bugIdsAreTheContractIdsInOrder() {
        assertThat(java.util.Arrays.stream(SampleBug.values()).map(SampleBug::id).toList()).containsExactly(
                "commit_before_process", "not_idempotent", "parallel_breaks_order", "crash_on_invalid",
                "no_dependency_timeout", "unbounded_buffer", "slow_poll_loop");
        assertThat(SampleBug.fromId("slow_poll_loop")).isEqualTo(SampleBug.SLOW_POLL_LOOP);
        assertThatThrownBy(() -> SampleBug.fromId("nope")).isInstanceOf(IllegalArgumentException.class);
    }
}
