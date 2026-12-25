package javarda;

/** Position score in centipawns from the side to move's point of view. */
public final class Evaluator {
    static final int[] VALUE = {0, 100, 320, 330, 500, 900, 0};
    private static final int[] PHASE = {0, 0, 1, 1, 2, 4, 0};
    // [piece type][square as seen by White], middlegame and endgame
    private static final int[][] MG = new int[7][64], EG = new int[7][64];
    private static final long[] FILE = new long[8], ADJACENT = new long[8];
    private static final long[][] AHEAD = new long[2][64];     // files around a pawn, in front of it

    static {
        int[] kingFile = {15, 30, 20, 0, 0, -5, 30, 20};
        for (int f = 0; f < 8; f++) FILE[f] = 0x0101010101010101L << f;
        for (int f = 0; f < 8; f++) ADJACENT[f] = (f > 0 ? FILE[f - 1] : 0) | (f < 7 ? FILE[f + 1] : 0);
        for (int s = 0; s < 64; s++) {
            int f = s % 8, r = s / 8;
            long span = FILE[f] | ADJACENT[f];
            AHEAD[0][s] = r == 7 ? 0 : span & (-1L << (8 * (r + 1)));
            AHEAD[1][s] = span & ((1L << (8 * r)) - 1);
            int centre = Math.min(f, 7 - f) + Math.min(r, 7 - r);     // 0 corner .. 6 middle
            boolean dOrE = f == 3 || f == 4;
            int pawn = (r - 1) * 4;
            if (dOrE && (r == 3 || r == 4)) pawn += 22;
            if (dOrE && r == 1) pawn -= 10;
            if (f == 2 && r == 3) pawn += 10;
            MG[Board.PAWN][s] = pawn;
            EG[Board.PAWN][s] = (r - 1) * (r - 1) * 5;
            MG[Board.KNIGHT][s] = EG[Board.KNIGHT][s] = (centre - 3) * 10 - (r == 0 ? 12 : 0);
            MG[Board.BISHOP][s] = EG[Board.BISHOP][s] = (centre - 3) * 5 - (r == 0 ? 15 : 0);
            MG[Board.ROOK][s] = (r == 6 ? 20 : 0) + (dOrE ? 8 : 0);
            EG[Board.ROOK][s] = r == 6 ? 20 : 0;
            MG[Board.QUEEN][s] = (centre - 3) * 2;
            EG[Board.QUEEN][s] = (centre - 3) * 6;
            MG[Board.KING][s] = r == 0 ? kingFile[f] : -20 * Math.min(r, 4);
            EG[Board.KING][s] = (centre - 3) * 12;
        }
    }

    private Evaluator() {}

    public static int evaluate(Board b) {
        Network net = Network.active;
        if (net == null || b.accWhite == null) return handWritten(b);
        return net.evaluate(b);
    }

    static int handWritten(Board b) {
        int mg = 0, eg = 0, phase = 0;
        long occupied = b.white | b.black;
        for (int sign = 1; sign >= -1; sign -= 2) {
            boolean isWhite = sign > 0;
            long own = isWhite ? b.white : b.black;
            long pawns = b.bb[6 + sign * Board.PAWN], enemyPawns = b.bb[6 - sign * Board.PAWN];
            for (long rest = own; rest != 0; rest &= rest - 1) {
                int i = Long.numberOfTrailingZeros(rest);
                int t = Math.abs(b.sq[i]), s = isWhite ? i : i ^ 56, file = i & 7;
                int m = VALUE[t] + MG[t][s], e = VALUE[t] + EG[t][s], moves;
                phase += PHASE[t];
                switch (t) {
                    case Board.PAWN:
                        long inFront = AHEAD[isWhite ? 0 : 1][i];
                        if ((inFront & FILE[file] & pawns) != 0) { m -= 10; e -= 20; }        // doubled
                        if ((ADJACENT[file] & pawns) == 0) { m -= 12; e -= 12; }              // isolated
                        if ((inFront & enemyPawns) == 0) {                                    // passed
                            int advance = (s >> 3) - 1;
                            m += advance * advance * 2;
                            e += 10 + advance * advance * 5;
                        }
                        break;
                    case Board.KNIGHT:
                        moves = Long.bitCount(Attacks.KNIGHT[i] & ~own) - 4;
                        m += moves * 3; e += moves * 3;
                        break;
                    case Board.BISHOP:
                        moves = Long.bitCount(Attacks.bishop(i, occupied) & ~own) - 6;
                        m += moves * 3; e += moves * 3;
                        break;
                    case Board.ROOK:
                        moves = Long.bitCount(Attacks.rook(i, occupied) & ~own) - 7;
                        m += moves * 3; e += moves * 3;
                        if ((FILE[file] & pawns) == 0) {                                      // open file
                            int bonus = (FILE[file] & enemyPawns) == 0 ? 25 : 12;
                            m += bonus; e += bonus / 2;
                        }
                        break;
                    case Board.QUEEN:
                        moves = Long.bitCount((Attacks.bishop(i, occupied) | Attacks.rook(i, occupied)) & ~own) - 13;
                        m += moves; e += moves * 2;
                        break;
                    default:
                        if (s < 8 && (file <= 2 || file >= 6)) {                              // pawn shield
                            for (int f = Math.max(0, file - 1); f <= Math.min(7, file + 1); f++) {
                                if ((pawns >>> ((isWhite ? 8 : 48) + f) & 1) != 0) m += 14;
                                else if ((pawns >>> ((isWhite ? 16 : 40) + f) & 1) != 0) m += 7;
                                else m -= 10;
                            }
                        }
                }
                mg += sign * m;
                eg += sign * e;
            }
            if (Long.bitCount(b.bb[6 + sign * Board.BISHOP]) > 1) { mg += sign * 30; eg += sign * 30; }
        }
        phase = Math.min(phase, 24);
        int score = (mg * phase + eg * (24 - phase)) / 24;
        return b.whiteToMove ? score : -score;
    }
}
