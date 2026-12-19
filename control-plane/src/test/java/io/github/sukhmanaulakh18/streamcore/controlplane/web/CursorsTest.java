package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CursorsTest {

    @Test
    void keysetRoundTrips() {
        Instant at = Instant.parse("2026-12-19T10:15:30.123456Z");
        UUID id = UUID.randomUUID();
        String cursor = Cursors.encodeKeyset(at, id);
        assertThat(cursor).matches("[A-Za-z0-9_-]+");
        assertThat(Cursors.decodeKeyset(cursor)).isEqualTo(new Cursors.Keyset(at, id));
    }

    @Test
    void textRoundTripsIncludingUnicode() {
        for (String s : new String[] {"orders", "topic.with-dots_and_underscores", "gruppe-é-😀"}) {
            assertThat(Cursors.decodeText(Cursors.encodeText(s))).isEqualTo(s);
        }
    }

    @Test
    void garbageIsA400() {
        String notAKeyset = Cursors.encodeText("hello");
        String badUuid = Cursors.encodeText("1.2|not-a-uuid");
        String invalidUtf8 = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[] {(byte) 0xff, (byte) 0xfe});
        for (String bad : new String[] {"!!!", "%%", notAKeyset, badUuid, "a.b|" + UUID.randomUUID()}) {
            assertThatThrownBy(() -> Cursors.decodeKeyset(bad)).as(bad).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.status().value()).isEqualTo(400);
                assertThat(e.errors()).extracting(ApiException.FieldError::field).containsExactly("cursor");
            });
        }
        assertThatThrownBy(() -> Cursors.decodeText("***")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> Cursors.decodeText(invalidUtf8)).isInstanceOf(ApiException.class);
    }
}
