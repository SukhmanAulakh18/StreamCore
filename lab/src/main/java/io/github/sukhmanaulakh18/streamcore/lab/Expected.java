package io.github.sukhmanaulakh18.streamcore.lab;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** What was actually produced in a phase: per key the number of distinct valid events, and the invalid keys. */
final class Expected {
    private final Map<String, Long> validPerKey = new HashMap<>();
    private final Set<String> invalidKeys = new HashSet<>();
    private long duplicates;

    synchronized void recordSent(Planned p) {
        if (p.duplicate()) {
            duplicates++;
        } else if (p.valid()) {
            validPerKey.merge(p.key(), 1L, Long::sum);
        } else {
            invalidKeys.add(p.key());
        }
    }

    synchronized long validCount() {
        return validPerKey.values().stream().mapToLong(Long::longValue).sum();
    }

    synchronized Map<String, Long> validPerKey() {
        return Map.copyOf(validPerKey);
    }

    synchronized Set<String> invalidKeys() {
        return Set.copyOf(invalidKeys);
    }

    synchronized long duplicates() {
        return duplicates;
    }
}
