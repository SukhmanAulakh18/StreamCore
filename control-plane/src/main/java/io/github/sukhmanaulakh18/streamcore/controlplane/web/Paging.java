package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import java.util.List;

/** Shared pagination helpers and the page envelope required by the contract. */
public final class Paging {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    public record Page<T>(List<T> items, String nextCursor) {}

    private Paging() {}

    public static int limit(Integer requested) {
        if (requested == null) {
            return DEFAULT_LIMIT;
        }
        if (requested < 1 || requested > MAX_LIMIT) {
            throw ApiException.validation("limit", "Must be between 1 and " + MAX_LIMIT + ".");
        }
        return requested;
    }
}
