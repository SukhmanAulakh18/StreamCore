package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Test-only: which directed links (from node, to node) currently drop traffic. */
final class LinkFilter {
    private final Set<Long> blocked = ConcurrentHashMap.newKeySet();

    private static long key(int from, int to) {
        return ((long) from << 32) | (to & 0xffffffffL);
    }

    /** Drop everything between a and b, in both directions. */
    void partition(int a, int b) {
        blocked.add(key(a, b));
        blocked.add(key(b, a));
    }

    void blockOneWay(int from, int to) {
        blocked.add(key(from, to));
    }

    void heal(int a, int b) {
        blocked.remove(key(a, b));
        blocked.remove(key(b, a));
    }

    void healAll() {
        blocked.clear();
    }

    boolean isBlocked(int from, int to) {
        return from >= 0 && blocked.contains(key(from, to));
    }
}
