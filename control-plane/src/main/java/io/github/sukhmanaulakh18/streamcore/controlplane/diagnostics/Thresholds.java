package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Rule thresholds, bound from {@code streamcore.diagnostics.thresholds.*} (documented in docs/diagnostics/README.md).
 *
 * @param skewMinMessages partition skew is only judged for a topic retaining at least this many messages
 * @param skewRatio       max/mean at or above this is skew
 * @param lagGrowthMin    a group's lag must have grown by at least this much between the samples
 * @param lagMin          and be at least this large in the second sample
 * @param skewMinGrowth   skew is judged by growth in the window only if the topic grew by at least this many messages;
 *                        otherwise by end offsets, so a handful of new messages cannot raise a warning
 * @param lagGrowthShareMin and the lag growth must be at least this share of the messages produced to the group's
 *                        partitions in the window (0.05: the group keeps up with less than 95% of incoming messages)
 */
public record Thresholds(
        @DefaultValue("1000") long skewMinMessages,
        @DefaultValue("3.0") double skewRatio,
        @DefaultValue("100") long lagGrowthMin,
        @DefaultValue("1000") long lagMin,
        @DefaultValue("100") long skewMinGrowth,
        @DefaultValue("0.05") double lagGrowthShareMin) {

    public static final Thresholds DEFAULTS = new Thresholds(1000, 3.0, 100, 1000, 100, 0.05);

    public Thresholds {
        if (skewMinMessages < 0 || skewMinGrowth < 1 || !(lagGrowthShareMin >= 0 && lagGrowthShareMin <= 1) || !(skewRatio > 1) || lagGrowthMin < 1 || lagMin < 0) {
            throw new IllegalArgumentException("streamcore.diagnostics.thresholds: skew-min-messages and lag-min must be"
                    + " >= 0, skew-ratio > 1, lag-growth-min and skew-min-growth >= 1, and lag-growth-share-min between 0 and 1.");
        }
    }
}
