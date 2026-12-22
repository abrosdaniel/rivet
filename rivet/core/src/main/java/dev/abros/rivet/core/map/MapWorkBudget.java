package dev.abros.rivet.core.map;

/** Bounded share of elapsed frame time, in nanoseconds. */
public final class MapWorkBudget {
    private MapWorkBudget() {}

    public static long samplingNanos(long elapsedNanos) {
        // Long bounds select Math.clamp(long, long, long); its (long, int, int)
        // overload returns int and would overflow before division at normal FPS.
        return Math.clamp(elapsedNanos, 1_000_000L, 50_000_000L) * 86_960L / 1_000_000L;
    }

    public enum Kind { SAMPLE, UPLOAD, PORTRAIT }

    /** One render-thread owner. Charge each admitted indivisible unit before requesting another.
     * Existing stage quotas remain with their owners. A first unit of each kind always progresses;
     * a costly upload/readback can therefore overrun the shared soft limit, but cannot starve peers. */
    public static final class Frame {
        private final boolean sharedLimit;
        private final int[] admitted = new int[Kind.values().length], deferred = new int[Kind.values().length];
        private final long[] charged = new long[Kind.values().length];
        private long limit = 2_000_000, spent;

        public Frame(boolean sharedLimit) { this.sharedLimit = sharedLimit; }
        public void begin(long elapsedNanos) {
            limit = Math.max(2_000_000, samplingNanos(elapsedNanos));
            spent = 0;
            java.util.Arrays.fill(admitted, 0);java.util.Arrays.fill(deferred, 0);java.util.Arrays.fill(charged, 0);
        }
        public boolean admit(Kind kind) {
            int index = kind.ordinal();
            if (!sharedLimit || spent < limit || admitted[index] == 0) { admitted[index]++;return true; }
            deferred[index]++;return false;
        }
        public void charge(Kind kind, long nanos) {
            if (nanos < 0 || admitted[kind.ordinal()] == 0) throw new IllegalArgumentException("Unadmitted map work or negative cost");
            charged[kind.ordinal()] = add(charged[kind.ordinal()], nanos);spent = add(spent, nanos);
        }
        private static long add(long a, long b) { return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b; }
        public long limit() { return limit; }
        public long spent() { return spent; }
        public long spent(Kind kind) { return charged[kind.ordinal()]; }
        public int admitted(Kind kind) { return admitted[kind.ordinal()]; }
        public int deferred(Kind kind) { return deferred[kind.ordinal()]; }
    }
}
