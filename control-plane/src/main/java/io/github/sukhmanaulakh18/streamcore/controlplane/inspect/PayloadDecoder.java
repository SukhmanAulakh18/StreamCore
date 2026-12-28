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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Turns raw bytes into a displayable, redacted, truncated {@link Payload}. JSON objects and arrays are redacted by
 * field name before anything else (T-9), then every text is masked by value ({@link ValueMasker}, T-35); everything
 * shown or matched by a filter comes from the redacted form. This is the only way record content becomes text.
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

    /** A name containing one of these is redacted: {@code mobileNumber}, {@code customer_email}, {@code authToken}. */
    private static final List<String> CONTAINED =
            List.of("email", "phone", "mobile", "address", "password", "secret", "token", "creditcard", "debitcard",
                    "cardnumber");

    /**
     * These match only a whole word of the name: as substrings they would hide {@code className} (ssn),
     * {@code discardReason} (card) and {@code scorecard}.
     */
    private static final Set<String> WORDS = Set.of("ssn", "card", "iban");

    private static final Pattern WORD_BREAK =
            Pattern.compile("[^\\p{L}\\p{N}]+|(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");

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

    /** Lower case without separators, so {@code Api-Key}, {@code api_key}, {@code api.key} and {@code APIKEY} match. */
    static String normalize(String name) {
        return SEPARATORS.matcher(name).replaceAll("").toLowerCase(Locale.ROOT);
    }

    public boolean isDenied(String fieldName) {
        String name = normalize(fieldName);
        if (denied.contains(name) || CONTAINED.stream().anyMatch(name::contains)) {
            return true;
        }
        for (String word : WORD_BREAK.split(fieldName)) {
            String lower = word.toLowerCase(Locale.ROOT);
            if (WORDS.contains(lower) || lower.endsWith("s") && WORDS.contains(lower.substring(0, lower.length() - 1))) {
                return true;
            }
        }
        return false;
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
                    JsonNode masked = maskValues(tree);
                    redacted |= !masked.equals(tree);
                    return text("json", JSON.writeValueAsString(masked), bytes.length, redacted, wantSearchText);
                }
            } catch (JacksonException notJson) {
                // fall through: shown as plain text
            }
        }
        String masked = ValueMasker.mask(text);
        return text("utf8", masked, bytes.length, !masked.equals(text), wantSearchText);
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
        // Base64 would carry personal data out unmasked (one Latin-1 byte is enough), so it is all or nothing.
        String latin1 = new String(bytes, StandardCharsets.ISO_8859_1);
        if (!ValueMasker.mask(latin1).equals(latin1)) {
            return text("utf8", REDACTED, bytes.length, true, wantSearchText);
        }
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

    /** A copy of the tree with every string, field name and card-like number masked by value. */
    private static JsonNode maskValues(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode out = JSON.createObjectNode();
            for (String name : object.propertyNames()) {
                String key = ValueMasker.mask(name);
                // Two names may mask to the same text; neither value is dropped.
                String free = key;
                for (int n = 2; out.has(free); n++) {
                    free = key + " " + n;
                }
                out.set(free, maskValues(object.get(name)));
            }
            return out;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode out = JSON.createArrayNode();
            array.forEach(element -> out.add(maskValues(element)));
            return out;
        }
        if (node.isString()) {
            String masked = ValueMasker.mask(node.stringValue());
            return masked.equals(node.stringValue()) ? node : StringNode.valueOf(masked);
        }
        if (node.isIntegralNumber()) {
            // Only a card number can be told from an identifier or a timestamp without punctuation.
            String digits = node.asString();
            return ValueMasker.mask(digits).equals(ValueMasker.CARD) ? StringNode.valueOf(ValueMasker.CARD) : node;
        }
        return node;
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
