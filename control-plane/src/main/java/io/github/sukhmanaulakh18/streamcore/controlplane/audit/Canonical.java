package io.github.sukhmanaulakh18.streamcore.controlplane.audit;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The canonical form an audit event is hashed in (ADR-0018): UTF-8 JSON, object keys sorted at every level, no
 * whitespace, timestamps as RFC 3339 with six fractional digits in UTC. Details may hold strings, integers,
 * booleans, null, arrays and objects only, so PostgreSQL's jsonb round trip cannot change them.
 */
final class Canonical {

    private static final DateTimeFormatter AT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private Canonical() {}

    static String at(Instant at) {
        return AT.format(at);
    }

    static String json(JsonMapper mapper, JsonNode node) {
        StringBuilder sb = new StringBuilder();
        write(mapper, node, sb);
        return sb.toString();
    }

    private static void write(JsonMapper mapper, JsonNode n, StringBuilder sb) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            sb.append("null");
        } else if (n.isObject()) {
            sb.append('{');
            boolean first = true;
            for (String name : new TreeSet<>(n.propertyNames())) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(mapper.writeValueAsString(name)).append(':');
                write(mapper, n.get(name), sb);
            }
            sb.append('}');
        } else if (n.isArray()) {
            sb.append('[');
            for (int i = 0; i < n.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                write(mapper, n.get(i), sb);
            }
            sb.append(']');
        } else if (n.isString()) {
            sb.append(mapper.writeValueAsString(n.stringValue()));
        } else if (n.isBoolean()) {
            sb.append(n.booleanValue());
        } else if (n.isIntegralNumber()) {
            sb.append(n.longValue());
        } else {
            sb.append(n.decimalValue().stripTrailingZeros().toPlainString());
        }
    }
}
