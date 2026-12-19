package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import io.github.sukhmanaulakh18.streamcore.controlplane.config.StreamcoreProperties;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.Payload;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Turns raw bytes into a displayable, redacted, truncated {@link Payload}. JSON objects and arrays are redacted by
 * field name before anything else (T-9); everything shown or matched by a filter comes from the redacted form.
 */
@Component
public class PayloadDecoder {

    public static final String REDACTED = "[REDACTED]";

    /** A payload plus the full redacted text used for filtering ({@code null} unless requested). */
    public record Decoded(Payload payload, String searchText) {}

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final int previewBytes;
    private final Set<String> denied = new HashSet<>();

    @Autowired
    public PayloadDecoder(StreamcoreProperties properties) {
        this(properties.events().previewBytes(), properties.events().redactFields());
    }

    public PayloadDecoder(int previewBytes, Iterable<String> redactFields) {
        this.previewBytes = previewBytes;
        redactFields.forEach(f -> denied.add(normalize(f)));
    }

    /** Lower case with {@code -} and {@code _} removed, so {@code Api-Key}, {@code api_key} and {@code APIKEY} match. */
    static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    public boolean isDenied(String fieldName) {
        return denied.contains(normalize(fieldName));
    }

    public Decoded decode(byte[] bytes, boolean wantSearchText) {
        if (bytes == null) {
            return null;
        }
        String text = strictUtf8(bytes);
        if (text == null) {
            return base64(bytes, wantSearchText);
        }
        String trimmed = text.stripLeading();
        if (!trimmed.isEmpty() && (trimmed.charAt(0) == '{' || trimmed.charAt(0) == '[')) {
            try {
                JsonNode tree = JSON.readTree(text);
                if (tree != null && (tree.isObject() || tree.isArray())) {
                    boolean redacted = redact(tree);
                    return text("json", JSON.writeValueAsString(tree), bytes.length, redacted, wantSearchText);
                }
            } catch (JacksonException notJson) {
                // fall through: shown as plain text
            }
        }
        return text("utf8", text, bytes.length, false, wantSearchText);
    }

    /** A header value whose header name is on the deny list. */
    public Payload redactedHeader(byte[] value) {
        return value == null ? null : new Payload("utf8", REDACTED, value.length, false, true);
    }

    private Decoded text(String encoding, String full, long size, boolean redacted, boolean wantSearchText) {
        String preview = truncateUtf8(full, previewBytes);
        boolean truncated = preview.length() < full.length();
        return new Decoded(new Payload(encoding, preview, size, truncated, redacted), wantSearchText ? full : null);
    }

    private Decoded base64(byte[] bytes, boolean wantSearchText) {
        int sourceLimit = previewBytes / 4 * 3;
        boolean truncated = bytes.length > sourceLimit;
        byte[] head = truncated ? java.util.Arrays.copyOf(bytes, sourceLimit) : bytes;
        String preview = Base64.getEncoder().encodeToString(head);
        String search = wantSearchText ? (truncated ? Base64.getEncoder().encodeToString(bytes) : preview) : null;
        return new Decoded(new Payload("base64", preview, bytes.length, truncated, false), search);
    }

    /** Replaces values of denied field names, recursively. Returns true if anything was replaced. */
    boolean redact(JsonNode node) {
        boolean changed = false;
        if (node instanceof ObjectNode object) {
            for (String name : new ArrayList<>(object.propertyNames())) {
                if (isDenied(name)) {
                    object.set(name, StringNode.valueOf(REDACTED));
                    changed = true;
                } else {
                    changed |= redact(object.get(name));
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                changed |= redact(element);
            }
        }
        return changed;
    }

    static String strictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** The longest prefix of {@code s} that is at most {@code maxBytes} in UTF-8, cut on a code point boundary. */
    static String truncateUtf8(String s, int maxBytes) {
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + size > maxBytes) {
                return s.substring(0, i);
            }
            bytes += size;
            i += Character.charCount(cp);
        }
        return s;
    }
}
