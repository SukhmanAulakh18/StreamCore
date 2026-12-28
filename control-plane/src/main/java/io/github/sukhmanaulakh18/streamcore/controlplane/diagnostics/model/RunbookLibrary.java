package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The sections of docs/runbooks/kafka-incidents.md, which the build copies into the jar. A section starts at a second
 * level heading; its anchor is the one GitHub gives that heading.
 */
final class RunbookLibrary {

    private static final String RESOURCE = "/runbooks/kafka-incidents.md";
    private static final String HEADING = "## ";

    private final Map<String, String> sections;

    private RunbookLibrary(Map<String, String> sections) {
        this.sections = sections;
    }

    static RunbookLibrary bundled() {
        try (InputStream in = RunbookLibrary.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("the jar lacks " + RESOURCE);
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static RunbookLibrary parse(String markdown) {
        Map<String, String> sections = new LinkedHashMap<>();
        String anchor = null;
        StringBuilder text = new StringBuilder();
        for (String line : markdown.lines().toList()) {
            if (line.startsWith(HEADING)) {
                put(sections, anchor, text);
                anchor = anchor(line.substring(HEADING.length()));
                text.setLength(0);
            }
            text.append(line).append('\n');
        }
        put(sections, anchor, text);
        return new RunbookLibrary(Collections.unmodifiableMap(sections));
    }

    /** {@code anchor} is null for the text before the first section, which is no section. */
    private static void put(Map<String, String> sections, String anchor, StringBuilder text) {
        if (anchor != null && sections.put(anchor, text.toString().strip()) != null) {
            throw new IllegalStateException("two runbook sections have the anchor " + anchor);
        }
    }

    private static String anchor(String heading) {
        return heading.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 -]", "").replace(' ', '-');
    }

    Set<String> anchors() {
        return sections.keySet();
    }

    /** The section, heading included, or null. */
    String section(Object anchor) {
        return anchor instanceof String s ? sections.get(s) : null;
    }
}
