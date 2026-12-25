package javarda;

/** Immutable and shared: every possible move exists once, so the search allocates none. */
public final class Move {
    public final int from, to, promotion;   // promotion: piece type or 0
    final int code;                         // index into ALL, used by the hash table
    private static final Move[] ALL = new Move[64 * 64 * 5];
    static {
        for (int i = 0; i < ALL.length; i++) {
            int p = i >> 12;
            ALL[i] = new Move(i & 63, (i >> 6) & 63, p == 0 ? 0 : p + 1, i);
        }
    }

    private Move(int from, int to, int promotion, int code) {
        this.code = code;
        this.from = from;
        this.to = to;
        this.promotion = promotion;
    }

    public static Move of(int from, int to, int promotion) {
        return ALL[from | (to << 6) | ((promotion == 0 ? 0 : promotion - 1) << 12)];
    }

    static Move fromCode(int code) { return ALL[code]; }

    private static String name(int s) { return "" + (char) ('a' + s % 8) + (char) ('1' + s / 8); }

    /** UCI long algebraic notation, e.g. e2e4 or e7e8q. */
    @Override public String toString() {
        String p = promotion == 0 ? "" : String.valueOf("pnbrqk".charAt(promotion - 1));
        return name(from) + name(to) + p;
    }
}
