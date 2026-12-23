package com.projects.raftkv.playground.jdk.java.util;

import java.util.random.RandomGenerator;

/**
 * {@link java.util.SplittableRandom} for the browser build: the SplitMix64 generator (Steele, Lea and Flood,
 * "Fast Splittable Pseudorandom Number Generators", OOPSLA 2014). It must return exactly the JDK's numbers:
 * a seed then replays the same run in the browser as on the JVM. JdkSubstitutesTest compares the two.
 */
public final class TSplittableRandom implements RandomGenerator {
    private static final long GOLDEN_GAMMA = 0x9e3779b97f4a7c15L;

    private long seed;
    private final long gamma;   // odd

    public TSplittableRandom(long seed) { this(seed, GOLDEN_GAMMA); }

    private TSplittableRandom(long seed, long gamma) {
        this.seed = seed;
        this.gamma = gamma;
    }

    public TSplittableRandom split() { return new TSplittableRandom(nextLong(), mixGamma(nextSeed())); }

    @Override public long nextLong() { return mix64(nextSeed()); }

    @Override public int nextInt() { return mix32(nextSeed()); }

    /** Uniform in [0, bound): mask for a power of two, otherwise reject the incomplete last interval. */
    @Override public int nextInt(int bound) {
        if (bound <= 0) throw new IllegalArgumentException("bound must be positive");
        int r = nextInt();
        int m = bound - 1;
        if ((bound & m) == 0) return r & m;
        int u = r >>> 1;
        while (u + m - (r = u % bound) < 0) u = nextInt() >>> 1;
        return r;
    }

    @Override public boolean nextBoolean() { return nextInt() < 0; }

    @Override public double nextDouble() { return (nextLong() >>> 11) * 0x1.0p-53; }

    private long nextSeed() { return seed += gamma; }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    private static int mix32(long z) {
        z = (z ^ (z >>> 33)) * 0x62a9d9ed799705f5L;
        return (int) (((z ^ (z >>> 28)) * 0xcb24d0a5c88c35b3L) >>> 32);
    }

    private static long mixGamma(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        z = (z ^ (z >>> 33)) | 1L;
        return Long.bitCount(z ^ (z >>> 1)) < 24 ? z ^ 0xaaaaaaaaaaaaaaaaL : z;
    }
}
