package io.github.sukhmanaulakh18.streamcore.engine.testing;

import java.util.Random;

/**
 * Seeded property testing: a property runs many tries over inputs drawn from one {@link Random}. A failure names the
 * seed and the try; rerunning with {@code -Dtests.seed=<seed>} replays the same inputs. There is no shrinking.
 */
public final class Seeds {

    /** One try: draw inputs from {@code random}, then assert. */
    @FunctionalInterface
    public interface Trial {
        void run(Random random) throws Exception;
    }

    private Seeds() {
    }

    public static void check(long defaultSeed, int tries, Trial trial) {
        long seed = Long.getLong("tests.seed", defaultSeed);
        Random random = new Random(seed);
        for (int i = 0; i < tries; i++) {
            try {
                trial.run(random);
            } catch (Exception | AssertionError e) {
                throw new AssertionError("property failed with seed " + seed + " at try " + i + " of " + tries
                        + " (rerun with -Dtests.seed=" + seed + "): " + e, e);
            }
        }
    }

    /** Uniform in [min, max], except that one draw in ten is an end of the range or a value next to zero. */
    public static long longIn(Random random, long min, long max) {
        if (random.nextInt(10) == 0) {
            long[] edges = {min, max, -1, 0, 1};
            long edge = edges[random.nextInt(edges.length)];
            if (edge >= min && edge <= max) return edge;
        }
        return random.nextLong(min, max + 1);
    }

    public static int intIn(Random random, int min, int max) {
        return (int) longIn(random, min, max);
    }

    /** Random content, length 0 to {@code maxSize}. */
    public static byte[] bytes(Random random, int maxSize) {
        byte[] out = new byte[intIn(random, 0, maxSize)];
        random.nextBytes(out);
        return out;
    }
}
