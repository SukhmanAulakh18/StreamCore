package io.github.sukhmanaulakh18.streamcore.lab;

/** Maps the index of an event to the time it is due, in milliseconds after the start of the phase. */
interface Schedule {
    long dueMs(long index);

    long total();

    static Schedule constant(long events, int ratePerSecond) {
        return new Schedule() {
            @Override
            public long dueMs(long i) {
                return i * 1000L / ratePerSecond;
            }

            @Override
            public long total() {
                return events;
            }
        };
    }

    /** {@code lead} seconds at the base rate, {@code burst} seconds at {@code multiplier} times it, then {@code tail}. */
    static Schedule burst(int rate, int multiplier, int leadSeconds, int burstSeconds, int tailSeconds) {
        long lead = (long) rate * leadSeconds;
        long burst = (long) rate * multiplier * burstSeconds;
        long tail = (long) rate * tailSeconds;
        return new Schedule() {
            @Override
            public long dueMs(long i) {
                if (i < lead) {
                    return i * 1000L / rate;
                }
                if (i < lead + burst) {
                    return leadSeconds * 1000L + (i - lead) * 1000L / ((long) rate * multiplier);
                }
                return (leadSeconds + burstSeconds) * 1000L + (i - lead - burst) * 1000L / rate;
            }

            @Override
            public long total() {
                return lead + burst + tail;
            }
        };
    }
}
