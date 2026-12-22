package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Every alert in deploy/observability/alerts.yml names a runbook file and heading that exist. */
class RunbookLinksTest {

    private static final Pattern RUNBOOK = Pattern.compile("runbook:\\s*(\\S+?)#(\\S+)");

    @Test
    void everyAlertHasItsRunbook() throws IOException {
        Path root = Path.of(System.getProperty("project.root"));
        String alerts = Files.readString(root.resolve("deploy/observability/alerts.yml"));
        Matcher m = RUNBOOK.matcher(alerts);
        int found = 0;
        while (m.find()) {
            found++;
            Path runbook = root.resolve(m.group(1));
            assertThat(runbook).exists();
            List<String> anchors = Files.readAllLines(runbook).stream().filter(l -> l.startsWith("#"))
                    .map(l -> l.replaceFirst("^#+\\s*", "").toLowerCase(Locale.ROOT)
                            .replaceAll("[^a-z0-9 -]", "").replace(' ', '-'))
                    .toList();
            assertThat(anchors).as(m.group(1)).contains(m.group(2));
        }
        assertThat(found).isEqualTo(alerts.split("- alert:", -1).length - 1).isPositive();
    }
}
