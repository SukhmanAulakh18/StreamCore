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

    private static DiagnosticReport.ModelSection proposing() {
        return JsonMapper.builder().build().readValue("{\"used\":true,\"status\":\"OK\",\"summary\":\"s\",\"proposal\":"
                + "{\"kind\":\"replay\",\"sourceTopic\":\"a.dlq\",\"targetTopic\":\"a\",\"sourcePartition\":0,"
                + "\"fromOffset\":0,\"toOffset\":1,\"reason\":\"r\",\"status\":\"open\"}}",
                DiagnosticReport.ModelSection.class);
    }

    @Test
    void aWorkspaceWithoutModelProposalsKeepsNone() {
        DiagnosticReport.ModelSection gated = proposing().underPolicy(false, true, true);

        assertThat(gated.proposal()).isNull();
        assertThat(gated.proposalDropped()).isEqualTo("disabled");
        assertThat(gated.summary()).isEqualTo("s");
        assertThat(gated.used()).isTrue();
    }

    @Test
    void aProposalIntoProductionNeedsASecondApprover() {
        DiagnosticReport.ModelSection refused = proposing().underPolicy(true, false, false);

        assertThat(refused.proposal()).isNull();
        assertThat(refused.proposalDropped()).isEqualTo("needs_second_approver");
        assertThat(proposing().underPolicy(true, false, true).proposal()).isNotNull();
        assertThat(proposing().underPolicy(true, true, false).proposal()).isNotNull();
    }
}
