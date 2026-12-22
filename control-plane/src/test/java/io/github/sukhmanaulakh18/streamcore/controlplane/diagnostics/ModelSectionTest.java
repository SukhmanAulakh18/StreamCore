package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.model.ModelResult;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ModelSectionTest {

    @Test
    void aSectionStoredBeforeM82StillReads() {
        DiagnosticReport.ModelSection section = JsonMapper.builder().build().readValue(
                "{\"used\":false,\"reason\":\"no model configured\"}", DiagnosticReport.ModelSection.class);

        assertThat(section.used()).isFalse();
        assertThat(section.reason()).isEqualTo("no model configured");
        assertThat(section.status()).isEqualTo(ModelResult.Status.SKIPPED);
        assertThat(section.hypotheses()).isEmpty();
        assertThat(section.turns()).isNull();
    }

    @Test
    void aHypothesisStoredWithoutACategoryReadsAsNull() {
        DiagnosticReport.ModelSection section = JsonMapper.builder().build().readValue(
                "{\"used\":true,\"status\":\"OK\",\"hypotheses\":[{\"cause\":\"c\",\"confidence\":\"low\","
                        + "\"evidence\":[],\"explanation\":\"e\",\"droppedEvidence\":0,\"unsupported\":true}]}",
                DiagnosticReport.ModelSection.class);

        assertThat(section.hypotheses()).singleElement().extracting("category").isNull();
    }
}
