package io.github.sukhmanaulakh18.streamcore.controlplane.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.controlplane.web.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;

class BootstrapServersTest {

    private static final List<String> DEFAULTS = List.of("localhost", "127.0.0.1", "kafka");

    @Test
    void parsesAndNormalizesAList() {
        var parsed = BootstrapServers.parse(" localhost:9092 , kafka:9093 ");
        assertThat(parsed).extracting(BootstrapServers.HostPort::host).containsExactly("localhost", "kafka");
        assertThat(BootstrapServers.normalize(parsed)).isEqualTo("localhost:9092,kafka:9093");
    }

    @Test
    void parsesBracketedIpv6() {
        var parsed = BootstrapServers.parse("[::1]:9092");
        assertThat(parsed).hasSize(1);
        assertThat(parsed.get(0).host()).isEqualTo("::1");
        assertThat(parsed.get(0).port()).isEqualTo(9092);
        assertThat(BootstrapServers.normalize(parsed)).isEqualTo("[::1]:9092");
        BootstrapServers.requireAllowed(parsed, List.of("::1"));
        BootstrapServers.requireAllowed(parsed, List.of("[::1]"));
    }

    @Test
    void rejectsBadSyntaxWith400() {
        for (String bad : List.of("localhost", "localhost:", ":9092", "localhost:0", "localhost:65536", "localhost:abc",
                "localhost:-1", "local host:9092", "a:1,,b:2", "[::1]9092", "[nothex!]:9092", "[localhost]:9092",
                "http://localhost:9092", "localhost:99999999999")) {
            assertThatThrownBy(() -> BootstrapServers.parse(bad)).as(bad).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.status().value()).isEqualTo(400);
                assertThat(e.errors()).extracting(ApiException.FieldError::field).containsExactly("bootstrapServers");
            });
        }
    }

    @Test
    void acceptsPortBounds() {
        assertThat(BootstrapServers.parse("localhost:1")).hasSize(1);
        assertThat(BootstrapServers.parse("localhost:65535")).hasSize(1);
    }

    @Test
    void allowlistIsExactAndCaseInsensitive() {
        BootstrapServers.requireAllowed(BootstrapServers.parse("LOCALHOST:9092,Kafka:9092,127.0.0.1:1"), DEFAULTS);
        assertThatThrownBy(() -> BootstrapServers.requireAllowed(BootstrapServers.parse("localhost.evil.com:9092"), DEFAULTS))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(422));
        assertThatThrownBy(() -> BootstrapServers.requireAllowed(BootstrapServers.parse("169.254.169.254:9092"), DEFAULTS))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(422));
    }

    @Test
    void oneDisallowedHostRejectsTheWholeList() {
        assertThatThrownBy(() -> BootstrapServers.requireAllowed(BootstrapServers.parse("localhost:9092,10.0.0.1:9092"), DEFAULTS))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void wildcardMatchesSubdomainsOnly() {
        List<String> allowed = List.of("*.example.com");
        assertThat(BootstrapServers.isAllowed("broker1.example.com", allowed)).isTrue();
        assertThat(BootstrapServers.isAllowed("a.b.EXAMPLE.com", allowed)).isTrue();
        assertThat(BootstrapServers.isAllowed("example.com", allowed)).isFalse();
        assertThat(BootstrapServers.isAllowed("evilexample.com", allowed)).isFalse();
        assertThat(BootstrapServers.isAllowed("example.com.evil.net", allowed)).isFalse();
    }

    @Test
    void emptyAllowlistAllowsNothing() {
        assertThat(BootstrapServers.isAllowed("localhost", List.of())).isFalse();
        assertThat(BootstrapServers.isAllowed("localhost", List.of(""))).isFalse();
    }
}
