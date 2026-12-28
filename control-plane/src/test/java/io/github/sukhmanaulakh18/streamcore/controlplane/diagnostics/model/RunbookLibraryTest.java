package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class RunbookLibraryTest {

    private final RunbookLibrary library = RunbookLibrary.bundled();

    @Test
    void everyCategoryButNoneAndOtherHasASectionAndThereAreNoOthers() {
        assertThat(library.anchors()).containsExactlyInAnyOrderElementsOf(CauseCategory.ALL.stream()
                .filter(c -> !c.equals(CauseCategory.NONE) && !c.equals(CauseCategory.OTHER)).toList());
    }

    @Test
    void eachSectionStartsAtItsOwnHeadingAndHasTheRunbookParts() {
        for (String anchor : library.anchors()) {
            String section = library.section(anchor);
            assertThat(section).startsWith("## " + anchor + "\n");
            assertThat(Arrays.stream(section.split("\n")).filter(l -> l.startsWith("#")).toList()).as(anchor)
                    .containsExactly("## " + anchor, "### Symptom", "### Likely causes", "### Checks", "### Fix",
                            "### Verify");
        }
    }

    @Test
    void anAnchorIsTheSlugOfItsHeadingAndARepeatIsRejected() {
        RunbookLibrary parsed = RunbookLibrary.parse("# Title\nintro\n## Lag, Without Members!\nbody\n");

        assertThat(parsed.anchors()).containsExactly("lag-without-members");
        assertThat(parsed.section("lag-without-members")).isEqualTo("## Lag, Without Members!\nbody");
        assertThat(parsed.section("title")).isNull();
        assertThat(parsed.section(null)).isNull();
        assertThatThrownBy(() -> RunbookLibrary.parse("## a\n## A\n")).isInstanceOf(IllegalStateException.class);
    }
}
