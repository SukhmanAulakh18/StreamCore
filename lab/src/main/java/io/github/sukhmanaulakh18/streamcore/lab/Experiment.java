package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.List;
import java.util.Map;

/** One catalogue entry; serialises to the {@code Experiment} schema of the API contract. */
public record Experiment(String id, String name, String description, List<String> invariants, List<String> catches,
        Map<String, Object> defaults, Map<String, Object> limits) {}
