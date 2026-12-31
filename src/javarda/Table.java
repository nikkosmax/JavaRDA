package javarda;

/**
 * Memory that survives from move to move and is shared by all search threads: the transposition table and
 * the move-ordering history. No locks: each entry stores key XOR data next to data, so an entry torn by two
 * writers fails the key check and is ignored.
 */
public final class Table {
    static final int EXACT = 1, LOWER = 2, UPPER = 3;
    private static final int WAYS = 4;

    private final long[] slots;          // pairs of (key ^ data, data), WAYS pairs per bucket
    private final int mask;
    private volatile int age;
    final int[][] history = new int[13][64];
    /** How far search results have differed from the static evaluation, by side and by pawns, white pieces and black pieces (x256). */
    final int[][] correction = new int[6][16384];
    final int[] continuation = new int[832 * 832];     // (earlier piece, target) x (piece, target)
    final int[] captures = new int[832 * 7];           // (piece, target, captured type)

    public Table(int megabytes) {
        long wanted = Math.max(1, megabytes) * 1024L * 1024L / (WAYS * 16);
        int buckets = (int) Long.highestOneBit(Math.min(wanted, 1L << 27));
        slots = new long[buckets * WAYS * 2];
        mask = buckets - 1;
    }

    public void clear() {
        java.util.Arrays.fill(slots, 0);
        for (int[] row : history) java.util.Arrays.fill(row, 0);
        java.util.Arrays.fill(continuation, 0);
        java.util.Arrays.fill(captures, 0);
        for (int[] row : correction) java.util.Arrays.fill(row, 0);
    }

    /** Permille of the table written by the current search, estimated from the first thousand slots. */
    int hashfull() {
        int used = 0, sample = Math.min(1000, slots.length / 2);
        for (int i = 0; i < sample; i++) if (slots[2 * i + 1] != 0 && age(slots[2 * i + 1]) == age) used++;
        return used * 1000 / sample;
    }

    void newSearch() {
        age = (age + 1) & 63;
        for (int[] row : history) for (int i = 0; i < 64; i++) row[i] /= 2;
        for (int i = 0; i < continuation.length; i++) continuation[i] /= 2;
        for (int i = 0; i < captures.length; i++) captures[i] /= 2;
    }

    /** The entry's data, or 0 when the position is not stored. */
    long probe(long key) {
        int base = ((int) (key >>> 32) & mask) * WAYS * 2;
        for (int i = base; i < base + WAYS * 2; i += 2) {
            long data = slots[i + 1];
            if ((slots[i] ^ data) == key && data != 0) return data;
        }
        return 0;
    }

    void store(long key, int move, int score, int eval, int depth, int bound) {
        int base = ((int) (key >>> 32) & mask) * WAYS * 2, victim = base, worst = Integer.MAX_VALUE;
        for (int i = base; i < base + WAYS * 2; i += 2) {
            long data = slots[i + 1];
            if (data == 0 || (slots[i] ^ data) == key) {
                if (data != 0) {
                    if (move == 0) move = move(data);
                    // Keep a clearly deeper result from this search unless the new one is exact.
                    if (bound != EXACT && depth + 3 < depth(data) && age(data) == age) return;
                }
                victim = i;
                break;
            }
            int value = depth(data) - 8 * ((age - age(data)) & 63);
            if (value < worst) { worst = value; victim = i; }
        }
        long data = move | (long) (score + 131072) << 15 | (long) depth << 33 | (long) bound << 41
                | (long) age << 43 | (long) (Math.max(-16000, Math.min(16000, eval)) + 16384) << 49;
        slots[victim] = key ^ data;
        slots[victim + 1] = data;
    }

    static int move(long data) { return (int) data & 0x7FFF; }
    static int score(long data) { return ((int) (data >>> 15) & 0x3FFFF) - 131072; }
    static int depth(long data) { return (int) (data >>> 33) & 0xFF; }
    static int bound(long data) { return (int) (data >>> 41) & 3; }
    private static int age(long data) { return (int) (data >>> 43) & 63; }
    static int eval(long data) { return (int) (data >>> 49) - 16384; }
}
