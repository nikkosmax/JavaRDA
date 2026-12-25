package javarda;

import java.util.Random;

/** Precomputed attack sets. Sliding pieces use magic bitboards whose multipliers are found at startup. */
final class Attacks {
    static final long[] KNIGHT = new long[64], KING = new long[64];
    static final long[][] PAWN = new long[2][64];          // [0 white, 1 black][square]
    private static final long[] ROOK_MASK = new long[64], BISHOP_MASK = new long[64];
    private static final long[] ROOK_MAGIC = new long[64], BISHOP_MAGIC = new long[64];
    private static final long[][] ROOK_TABLE = new long[64][], BISHOP_TABLE = new long[64][];
    private static final int[][] LINE = {{1,0},{0,-1},{-1,0},{0,1}}, DIAG = {{1,1},{1,-1},{-1,-1},{-1,1}};

    static {
        int[][] jumps = {{1,2},{2,1},{2,-1},{1,-2},{-1,-2},{-2,-1},{-2,1},{-1,2}};
        Random random = new Random(20261224L);
        for (int s = 0; s < 64; s++) {
            for (int[] d : jumps) KNIGHT[s] |= bit(s % 8 + d[0], s / 8 + d[1]);
            for (int[] d : LINE) KING[s] |= bit(s % 8 + d[0], s / 8 + d[1]);
            for (int[] d : DIAG) KING[s] |= bit(s % 8 + d[0], s / 8 + d[1]);
            PAWN[0][s] = bit(s % 8 - 1, s / 8 + 1) | bit(s % 8 + 1, s / 8 + 1);
            PAWN[1][s] = bit(s % 8 - 1, s / 8 - 1) | bit(s % 8 + 1, s / 8 - 1);
            ROOK_MASK[s] = mask(s, LINE);
            BISHOP_MASK[s] = mask(s, DIAG);
            ROOK_TABLE[s] = find(s, ROOK_MASK[s], LINE, ROOK_MAGIC, random);
            BISHOP_TABLE[s] = find(s, BISHOP_MASK[s], DIAG, BISHOP_MAGIC, random);
        }
    }

    private static long bit(int f, int r) { return f >= 0 && f < 8 && r >= 0 && r < 8 ? 1L << (r * 8 + f) : 0; }

    private static long slow(int s, long occupied, int[][] dirs) {
        long out = 0;
        for (int[] d : dirs) {
            int f = s % 8 + d[0], r = s / 8 + d[1];
            while (bit(f, r) != 0) {
                out |= bit(f, r);
                if ((occupied & bit(f, r)) != 0) break;
                f += d[0];
                r += d[1];
            }
        }
        return out;
    }

    /** Squares whose occupancy matters: each ray without its last square. */
    private static long mask(int s, int[][] dirs) {
        long out = 0;
        for (int[] d : dirs) {
            int f = s % 8 + d[0], r = s / 8 + d[1];
            while (bit(f + d[0], r + d[1]) != 0) {
                out |= bit(f, r);
                f += d[0];
                r += d[1];
            }
        }
        return out;
    }

    private static long[] find(int s, long mask, int[][] dirs, long[] magics, Random random) {
        int bits = Long.bitCount(mask), size = 1 << bits;
        long[] occupancy = new long[size], attack = new long[size], table = new long[size];
        long subset = 0;
        for (int i = 0; i < size; i++) {
            occupancy[i] = subset;
            attack[i] = slow(s, subset, dirs);
            subset = (subset - mask) & mask;
        }
        int[] used = new int[size];
        for (int attempt = 1; ; attempt++) {
            long magic = random.nextLong() & random.nextLong() & random.nextLong();
            boolean ok = true;
            for (int i = 0; i < size && ok; i++) {
                int index = (int) ((occupancy[i] * magic) >>> (64 - bits));
                if (used[index] != attempt) {
                    used[index] = attempt;
                    table[index] = attack[i];
                } else ok = table[index] == attack[i];
            }
            if (ok) {
                magics[s] = magic;
                return table;
            }
        }
    }

    static long rook(int s, long occupied) {
        long[] t = ROOK_TABLE[s];
        return t[(int) (((occupied & ROOK_MASK[s]) * ROOK_MAGIC[s]) >>> (64 - Long.bitCount(ROOK_MASK[s])))];
    }

    static long bishop(int s, long occupied) {
        long[] t = BISHOP_TABLE[s];
        return t[(int) (((occupied & BISHOP_MASK[s]) * BISHOP_MAGIC[s]) >>> (64 - Long.bitCount(BISHOP_MASK[s])))];
    }

    private Attacks() {}
}
