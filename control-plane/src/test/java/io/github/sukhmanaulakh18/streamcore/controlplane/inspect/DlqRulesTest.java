package io.github.sukhmanaulakh18.streamcore.controlplane.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DlqRulesTest {

    @Test
    void conventionIsTheFourCaseSensitiveSuffixes() {
        for (String yes : new String[] {"a.dlq", "a-dlq", "a.DLT", "a-dlt", ".dlq"}) {
            assertThat(DlqRules.status(yes, null)).as(yes).isEqualTo("convention");
        }
        for (String no : new String[] {"a.DLQ", "a-DLQ", "a.dlt", "a-DLT", "a_dlq", "adlq", "dlq", "a.dlq.bak", "dlq-a"}) {
            assertThat(DlqRules.status(no, null)).as(no).isEqualTo("no");
        }
    }

    @Test
    void anExplicitMarkWinsEitherWay() {
        assertThat(DlqRules.status("plain", true)).isEqualTo("marked");
        assertThat(DlqRules.status("a.dlq", true)).isEqualTo("marked");
        assertThat(DlqRules.status("a.dlq", false)).isEqualTo("no");
    }
}
