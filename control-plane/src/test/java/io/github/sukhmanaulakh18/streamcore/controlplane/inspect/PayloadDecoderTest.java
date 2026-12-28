package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Payload;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.PayloadDecoder.Decoded;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.junit.jupiter.api.Test;

class PayloadDecoderTest {

    private static final List<String> DENY = List.of("password", "passwd", "secret", "token", "accesstoken",
            "refreshtoken", "apikey", "authorization", "cookie", "ssn", "creditcard", "cardnumber", "cvv", "pin",
            "privatekey");

    private final PayloadDecoder decoder = new PayloadDecoder(4096, DENY);

    /** The application's defaults, bound from no configuration at all. */
    private static StreamcoreProperties bound() {
        return new Binder(new MapConfigurationPropertySource(Map.of("streamcore.keyring", "x")))
                .bindOrCreate("streamcore", StreamcoreProperties.class);
    }

    private Payload decode(String text) {
        return decoder.decode(text.getBytes(StandardCharsets.UTF_8), false).payload();
    }

    @Test
    void personalFieldsAreRedactedByDefaultWhateverTheirCaseSeparatorsOrDepth() {
        Payload p = new PayloadDecoder(4096, bound().events().redactFields()).decode("""
                {"Email":"a@b.test","e-mail":"a@b.test","customer":{"email_address":"a@b.test","phone":"1",
                 "phoneNumber":"2","list":[{"ADDRESS":{"street":"x"}}]},"customerEmail":"a@b.test"}
                """.getBytes(StandardCharsets.UTF_8), false).payload();
        assertThat(p.text()).isEqualTo("{\"Email\":\"[REDACTED]\",\"e-mail\":\"[REDACTED]\",\"customer\":"
                + "{\"email_address\":\"[REDACTED]\",\"phone\":\"[REDACTED]\",\"phoneNumber\":\"[REDACTED]\","
                + "\"list\":[{\"ADDRESS\":\"[REDACTED]\"}]},\"customerEmail\":\"[REDACTED]\"}");
    }

    @Test
    void nullStaysNull() {
        assertThat(decoder.decode(null, true)).isNull();
    }

    @Test
    void plainTextIsUtf8AndNeverRedacted() {
        Payload p = decode("password: hunter2");
        assertThat(p.encoding()).isEqualTo("utf8");
        assertThat(p.text()).isEqualTo("password: hunter2");
        assertThat(p.redacted()).isFalse();
        assertThat(p.sizeBytes()).isEqualTo(17);
        assertThat(p.truncated()).isFalse();
    }

    @Test
    void nestedJsonIsRedactedAndRewrittenCompactly() {
        Payload p = decode("""
                { "user": "alice", "password": "hunter2",
                  "nested": { "apiKey": "abc", "list": [ { "Access-Token": "t", "ok": 1 } ] } }
                """);
        assertThat(p.encoding()).isEqualTo("json");
        assertThat(p.redacted()).isTrue();
        assertThat(p.text()).isEqualTo(
                "{\"user\":\"alice\",\"password\":\"[REDACTED]\",\"nested\":{\"apiKey\":\"[REDACTED]\","
                        + "\"list\":[{\"Access-Token\":\"[REDACTED]\",\"ok\":1}]}}");
    }

    @Test
    void fieldNamesAreNormalizedBeforeMatching() {
        Payload p = decode("{\"Api-Key\":\"1\",\"API_KEY\":\"2\",\"APIKEY\":\"3\",\"Credit_Card\":\"4\","
                + "\"user-name\":\"keep\",\"passwordHint\":\"[REDACTED]\"}");
        assertThat(p.text()).isEqualTo("{\"Api-Key\":\"[REDACTED]\",\"API_KEY\":\"[REDACTED]\",\"APIKEY\":\"[REDACTED]\","
                + "\"Credit_Card\":\"[REDACTED]\",\"user-name\":\"keep\",\"passwordHint\":\"[REDACTED]\"}");
    }

    @Test
    void redactsInsideTopLevelArraysAndReplacesWholeSubtrees() {
        Payload p = decode("[{\"password\":\"p\"},1,\"x\",{\"secret\":{\"a\":1}}]");
        assertThat(p.encoding()).isEqualTo("json");
        assertThat(p.text()).isEqualTo("[{\"password\":\"[REDACTED]\"},1,\"x\",{\"secret\":\"[REDACTED]\"}]");
    }

    @Test
    void jsonWithoutSecretsIsNotMarkedRedacted() {
        Payload p = decode("{\"a\":1}");
        assertThat(p.encoding()).isEqualTo("json");
        assertThat(p.redacted()).isFalse();
    }

    @Test
    void numbersKeepTheirPrecision() {
        assertThat(decode("{\"n\":1.10,\"big\":12345678901234567890}").text())
                .isEqualTo("{\"n\":1.10,\"big\":12345678901234567890}");
    }

    @Test
    void jsonScalarsAndBrokenJsonAreUtf8() {
        for (String s : new String[] {"123", "\"text\"", "{not json", "[1,2", "{\"a\":1} trailing"}) {
            assertThat(decode(s).encoding()).as(s).isEqualTo("utf8");
            assertThat(decode(s).text()).isEqualTo(s);
        }
    }

    @Test
    void invalidUtf8IsBase64() {
        Payload p = decoder.decode(new byte[] {(byte) 0xff, (byte) 0xfe, 0, 1}, false).payload();
        assertThat(p.encoding()).isEqualTo("base64");
        assertThat(p.text()).isEqualTo("//4AAQ==");
        assertThat(p.sizeBytes()).isEqualTo(4);
        assertThat(p.truncated()).isFalse();
    }

    @Test
    void textIsTruncatedOnACodePointBoundary() {
        PayloadDecoder small = new PayloadDecoder(9, DENY);
        Payload twoByte = small.decode("ééééééé".getBytes(StandardCharsets.UTF_8), false).payload();
        assertThat(twoByte.text()).isEqualTo("éééé"); // 8 bytes; a fifth would need 10
        assertThat(twoByte.truncated()).isTrue();
        assertThat(twoByte.sizeBytes()).isEqualTo(14);

        PayloadDecoder seven = new PayloadDecoder(7, DENY);
        Payload emoji = seven.decode("😀😀😀".getBytes(StandardCharsets.UTF_8), false).payload();
        assertThat(emoji.text()).isEqualTo("😀");
        assertThat(emoji.text().getBytes(StandardCharsets.UTF_8)).hasSize(4);

        Payload exact = new PayloadDecoder(4, DENY).decode("abcd".getBytes(StandardCharsets.UTF_8), false).payload();
        assertThat(exact.truncated()).isFalse();
    }

    @Test
    void base64TruncatesTheSourceBytesFirst() {
        PayloadDecoder small = new PayloadDecoder(8, DENY);
        byte[] bytes = new byte[100];
        java.util.Arrays.fill(bytes, (byte) 0xff);
        Payload p = small.decode(bytes, false).payload();
        assertThat(p.encoding()).isEqualTo("base64");
        assertThat(p.truncated()).isTrue();
        assertThat(p.text()).hasSize(8);
        assertThat(p.sizeBytes()).isEqualTo(100);
    }

    @Test
    void searchTextIsTheRedactedFullTextNotTheSecret() {
        Decoded d = decoder.decode("{\"password\":\"hunter2\",\"user\":\"alice\"}".getBytes(StandardCharsets.UTF_8), true);
        assertThat(d.searchText()).doesNotContain("hunter2").contains("[REDACTED]").contains("alice");
    }

    @Test
    void searchTextCoversTheWholeValueEvenWhenThePreviewIsTruncated() {
        PayloadDecoder small = new PayloadDecoder(5, DENY);
        Decoded d = small.decode("0123456789needle".getBytes(StandardCharsets.UTF_8), true);
        assertThat(d.payload().text()).isEqualTo("01234");
        assertThat(d.searchText()).contains("needle");
    }

    @Test
    void searchTextIsOnlyBuiltWhenAsked() {
        assertThat(decoder.decode("x".getBytes(StandardCharsets.UTF_8), false).searchText()).isNull();
    }

    @Test
    void deniedHeaderNamesUseTheSameNormalization() {
        assertThat(decoder.isDenied("Authorization")).isTrue();
        assertThat(decoder.isDenied("x-api-key")).isFalse();
        assertThat(decoder.isDenied("Api_Key")).isTrue();
        Payload p = decoder.redactedHeader("Bearer abc".getBytes(StandardCharsets.UTF_8));
        assertThat(p.text()).isEqualTo("[REDACTED]");
        assertThat(p.redacted()).isTrue();
        assertThat(p.sizeBytes()).isEqualTo(10);
        assertThat(decoder.redactedHeader(null)).isNull();
    }
}
