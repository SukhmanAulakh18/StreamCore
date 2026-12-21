package io.github.sukhmanaulakh18.streamcore.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LimitsAndNamesTest {

    @Test
    void defaultMaxDurationIsTwoMinutesAndTheLimitFifteen() {
        RunConfig c = ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of());
        assertThat(c.integer("maxDurationSeconds")).isEqualTo(120);
        assertThat(ExperimentCatalog.get(ExperimentId.DUPLICATE).limits()).containsEntry("maxDurationSeconds", 900);
        assertThat(ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("maxDurationSeconds", 900))
                .integer("maxDurationSeconds")).isEqualTo(900);
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("maxDurationSeconds", 901)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("limit");
    }

    @Test
    void eventsAreLimitedToOneMillion() {
        assertThat(ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("events", 1_000_000)).longValue("events"))
                .isEqualTo(1_000_000);
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("events", 1_000_001)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("events");
    }

    @Test
    void rateIsLimited() {
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("ratePerSecond", 10_001)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBurstThatWouldExceedTheEventLimitIsRejected() {
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.BURST,
                Map.of("ratePerSecond", 10_000, "burstMultiplier", 100, "burstSeconds", 100)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unknownNegativeAndNonNumericSettingsAreRejected() {
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("nope", 1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown setting");
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("events", -1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("events", "many")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("events", "1.5")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stringValuesFromTheCliAreCoercedToTheTypeOfTheDefault() {
        RunConfig c = ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("events", "50", "duplicateRatio", "0.5"));
        assertThat(c.integer("events")).isEqualTo(50);
        assertThat(c.decimal("duplicateRatio")).isEqualTo(0.5);
    }

    @Test
    void dependencyFailureIsUnavailableWithoutToxiproxyAndNothingIsCreated() {
        Target t = new Target("localhost:1", Map.of(), "jdbc:postgresql://localhost:1/x", "u", "p", null);
        assertThatThrownBy(() -> LabRunner.run(LabRunRequest.of(ExperimentId.DEPENDENCY_FAILURE, Map.of(), java.util.Set.of()),
                t, null, null)).isInstanceOf(LabException.Unavailable.class).hasMessageContaining("Toxiproxy");
    }

    @Test
    void runScopedNamesFollowTheRunId() {
        UUID id = RunIds.newRunId();
        assertThat(RunIds.ordersTopic(id)).isEqualTo("lab-" + id + "-orders");
        assertThat(RunIds.dlqTopic(id)).isEqualTo("lab-" + id + "-orders-dlq");
        assertThat(RunIds.effectsTable(id)).isEqualTo("lab_effects_" + id.toString().replace("-", ""))
                .matches("lab_effects_[0-9a-f]{32}");
        assertThat(RunIds.fromTopic(RunIds.ordersTopic(id))).isEqualTo(id);
        assertThat(RunIds.fromTopic(RunIds.dlqTopic(id))).isEqualTo(id);
        assertThat(RunIds.fromTable(RunIds.effectsTable(id))).isEqualTo(id);
        assertThat(RunIds.fromTopic("orders")).isNull();
        assertThat(RunIds.fromTopic("lab-notauuid-orders")).isNull();
        assertThat(RunIds.fromTable("lab_effects_xyz")).isNull();
    }

    @Test
    void runIdsAreUuidV7WithTheirCreationTime() {
        Instant before = Instant.now().minusMillis(5);
        UUID id = RunIds.newRunId();
        assertThat(id.version()).isEqualTo(7);
        assertThat(RunIds.createdAt(id)).isBetween(before, Instant.now().plusMillis(5));
        assertThat(RunIds.createdAt(UUID.randomUUID())).isNull();
        assertThat(RunIds.newRunId()).isNotEqualTo(id);
    }

    @Test
    void settingsThatLeaveNothingToJudgeAreRejected() {
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("maxDurationSeconds", 0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxDurationSeconds");
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.DUPLICATE, Map.of("baselineEvents", 0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("baselineEvents");
        assertThatThrownBy(() -> ExperimentCatalog.resolve(ExperimentId.INVALID_SCHEMA, Map.of("invalidRatio", 0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("invalidRatio");
    }
}
