package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Threat T-5, the honest version: every {@code .sql(} argument in main sources must be string literals (also text
 * blocks) joined with {@code +} and upper-case constants only, so no request value can reach the statement text; values
 * go through named parameters. This is a source scan, not a proof: it does not follow data flow into the constants
 * themselves, and it does not cover SQL built elsewhere.
 */
class SqlRuleTest {

    @Test
    void sqlStatementsAreConstantTextOnly() throws IOException {
        Path root = Path.of(System.getProperty("user.dir"), "src/main/java");
        List<String> violations = new ArrayList<>();
        int calls = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                assertThat(src).as(file + " must not use raw JDBC statements")
                        .doesNotContain("createStatement(").doesNotContain("prepareStatement(");
                int from = 0;
                while (true) {
                    int at = src.indexOf(".sql(", from);
                    if (at < 0) {
                        break;
                    }
                    int start = at + 5;
                    int end = matchingParen(src, start - 1);
                    String stripped = stripLiterals(src.substring(start, end));
                    String rest = stripped.replaceAll("[+\\s]", "");
                    if (!rest.matches("([A-Z][A-Z0-9_]*)*")) {
                        violations.add(file.getFileName() + ": .sql(" + stripped.strip() + ")");
                    }
                    calls++;
                    from = end;
                }
            }
        }
        assertThat(calls).as("scanned .sql( calls").isGreaterThan(40);
        assertThat(violations).isEmpty();
    }

    @Test
    void theScannerRejectsAConcatenatedValue() {
        assertThat(stripLiterals("\"select * from t where a = '\" + name + \"'\"").replaceAll("[+\\s]", ""))
                .isEqualTo("name");
    }

    private static int matchingParen(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (s.startsWith("\"\"\"", i)) {
                i = s.indexOf("\"\"\"", i + 3) + 2;
            } else if (c == '"') {
                i++;
                while (s.charAt(i) != '"') {
                    i += s.charAt(i) == '\\' ? 2 : 1;
                }
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        throw new IllegalStateException("unbalanced");
    }

    private static String stripLiterals(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (s.startsWith("\"\"\"", i)) {
                i = s.indexOf("\"\"\"", i + 3) + 2;
            } else if (s.charAt(i) == '"') {
                i++;
                while (s.charAt(i) != '"') {
                    i += s.charAt(i) == '\\' ? 2 : 1;
                }
            } else {
                out.append(s.charAt(i));
            }
        }
        return out.toString();
    }
}
