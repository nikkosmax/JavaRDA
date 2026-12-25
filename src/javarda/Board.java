package javarda;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Position and rules. Square 0 = a1, 63 = h8. White pieces are positive, black negative. */
public final class Board {
    public static final int PAWN = 1, KNIGHT = 2, BISHOP = 3, ROOK = 4, QUEEN = 5, KING = 6;
    public static final String START = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    /** Read-only for callers; change positions through apply(). */
    public final int[] sq = new int[64];
    public boolean whiteToMove = true;
    public int castling;          // bits: 1=K 2=Q 4=k 8=q
    public int epSquare = -1;
    public int halfmoveClock;

    final long[] bb = new long[13];      // one set per piece, index piece + 6
    long white, black;
    private long pieceHash;
    int[] accWhite, accBlack;            // network accumulators, null without a network
    // In the search the accumulators are filled in only when a position is evaluated: until then the board
    // remembers its predecessor and the pieces that changed.
    private Board parent;
    private int changes;
    private final int[] changed = new int[4];     // (piece + 6) * 128 + square * 2 + (1 if added)

    private static final long[][] ZOBRIST = new long[13][64];
    private static final long[] ZEXTRA = new long[1 + 16 + 8];
    static {
        Random r = new Random(1234567L);
        for (long[] row : ZOBRIST) for (int i = 0; i < 64; i++) row[i] = r.nextLong();
        for (int i = 0; i < ZEXTRA.length; i++) ZEXTRA[i] = r.nextLong();
    }

    public Board() {}

    public Board copy() {
        Board b = new Board();
        copyInto(b);
        return b;
    }

    /** Overwrites b with this position, reusing its arrays. */
    void copyInto(Board b) {
        copyPosition(b);
        b.parent = null;
        if (accWhite == null) b.accWhite = b.accBlack = null;
        else {
            materialise();
            b.ensureAccumulators(accWhite.length);
            System.arraycopy(accWhite, 0, b.accWhite, 0, accWhite.length);
            System.arraycopy(accBlack, 0, b.accBlack, 0, accBlack.length);
        }
    }

    private void copyPosition(Board b) {
        System.arraycopy(sq, 0, b.sq, 0, 64);
        System.arraycopy(bb, 0, b.bb, 0, 13);
        b.white = white;
        b.black = black;
        b.pieceHash = pieceHash;
        b.whiteToMove = whiteToMove;
        b.castling = castling;
        b.epSquare = epSquare;
        b.halfmoveClock = halfmoveClock;
    }

    private void ensureAccumulators(int size) {
        if (accWhite == null || accWhite.length != size) {
            accWhite = new int[size];
            accBlack = new int[size];
        }
    }

    /** Copies the position into b, which will compute its accumulators from this board when asked. */
    private void follow(Board b) {
        copyPosition(b);
        b.changes = 0;
        if (accWhite == null) {
            b.accWhite = b.accBlack = null;
            b.parent = null;
        } else {
            b.ensureAccumulators(accWhite.length);
            b.parent = this;
        }
    }

    /** Brings the accumulators up to date. The predecessor must not have changed since follow(). */
    void materialise() {
        if (parent == null) return;
        parent.materialise();
        Network.active.apply(parent, this, changed, changes);
        parent = null;
    }

    /** Puts a piece on a square (0 empties it) and keeps every derived structure in step. */
    private void set(int s, int piece) {
        int old = sq[s];
        long bit = 1L << s;
        if (old != 0) {
            bb[old + 6] &= ~bit;
            if (old > 0) white &= ~bit; else black &= ~bit;
            pieceHash ^= ZOBRIST[old + 6][s];
            if (parent != null) changed[changes++] = (old + 6) * 128 + s * 2;
            else if (accWhite != null) Network.active.update(this, old, s, -1);
        }
        sq[s] = piece;
        if (piece != 0) {
            bb[piece + 6] |= bit;
            if (piece > 0) white |= bit; else black |= bit;
            pieceHash ^= ZOBRIST[piece + 6][s];
            if (parent != null) changed[changes++] = (piece + 6) * 128 + s * 2 + 1;
            else if (accWhite != null) Network.active.update(this, piece, s, 1);
        }
    }

    /** Parses a FEN, rejecting positions the engine cannot play with an IllegalArgumentException. */
    public static Board fromFen(String fen) {
        String[] p = fen.trim().split("\\s+");
        Board b = new Board();
        String[] ranks = p[0].split("/", -1);
        require(ranks.length == 8, "board needs 8 ranks");
        for (int r = 0; r < 8; r++) {
            int rank = 7 - r, file = 0;
            for (char c : ranks[r].toCharArray()) {
                if (c >= '1' && c <= '8') file += c - '0';
                else {
                    int type = "pnbrqk".indexOf(Character.toLowerCase(c)) + 1;
                    require(type > 0 && file < 8, "bad rank " + ranks[r]);
                    require(type != PAWN || rank > 0 && rank < 7, "pawn on a back rank");
                    b.set(rank * 8 + file++, Character.isUpperCase(c) ? type : -type);
                }
            }
            require(file == 8, "bad rank " + ranks[r]);
        }
        require(Long.bitCount(b.bb[6 + KING]) == 1 && Long.bitCount(b.bb[6 - KING]) == 1, "each side needs one king");
        require(Long.bitCount(b.white) <= 16 && Long.bitCount(b.black) <= 16, "too many pieces");
        require(p.length < 2 || p[1].equals("w") || p[1].equals("b"), "side to move must be w or b");
        b.whiteToMove = p.length < 2 || p[1].equals("w");
        require(!b.inCheck(!b.whiteToMove), "the side that just moved is in check");
        if (p.length > 2) {
            require(p[2].matches("-|[KQkq]+"), "bad castling field");
            // Rights without the king and rook on their squares are dropped.
            if (p[2].indexOf('K') >= 0 && b.sq[4] == KING && b.sq[7] == ROOK) b.castling |= 1;
            if (p[2].indexOf('Q') >= 0 && b.sq[4] == KING && b.sq[0] == ROOK) b.castling |= 2;
            if (p[2].indexOf('k') >= 0 && b.sq[60] == -KING && b.sq[63] == -ROOK) b.castling |= 4;
            if (p[2].indexOf('q') >= 0 && b.sq[60] == -KING && b.sq[56] == -ROOK) b.castling |= 8;
        }
        if (p.length > 3 && !p[3].equals("-")) {
            require(p[3].matches("[a-h][36]"), "bad en passant square");
            int ep = (p[3].charAt(1) - '1') * 8 + p[3].charAt(0) - 'a', step = b.whiteToMove ? -8 : 8;
            if (ep / 8 == (b.whiteToMove ? 5 : 2) && b.sq[ep] == 0 && b.sq[ep + step] == (b.whiteToMove ? -PAWN : PAWN))
                b.epSquare = ep;
        }
        if (p.length > 4) {
            require(p[4].matches("\\d{1,4}"), "bad halfmove clock");
            b.halfmoveClock = Integer.parseInt(p[4]);
        }
        if (Network.active != null) Network.active.refresh(b);
        return b;
    }

    private static void require(boolean ok, String problem) {
        if (!ok) throw new IllegalArgumentException("invalid FEN: " + problem);
    }

    public boolean attacked(int target, boolean byWhite) {
        int s = byWhite ? 1 : -1;
        if ((Attacks.PAWN[byWhite ? 1 : 0][target] & bb[6 + s * PAWN]) != 0) return true;
        if ((Attacks.KNIGHT[target] & bb[6 + s * KNIGHT]) != 0) return true;
        if ((Attacks.KING[target] & bb[6 + s * KING]) != 0) return true;
        long occupied = white | black, queens = bb[6 + s * QUEEN];
        return (Attacks.bishop(target, occupied) & (bb[6 + s * BISHOP] | queens)) != 0
                || (Attacks.rook(target, occupied) & (bb[6 + s * ROOK] | queens)) != 0;
    }

    public boolean inCheck(boolean side) {
        long king = bb[side ? 6 + KING : 6 - KING];
        return king != 0 && attacked(Long.numberOfTrailingZeros(king), !side);
    }

    public List<Move> legalMoves() {
        List<Move> legal = new ArrayList<Move>(48);
        for (Move m : pseudoMoves()) if (isLegal(m)) legal.add(m);
        return legal;
    }

    /** Whether a pseudo-legal move leaves the own king safe, without building the new position. */
    boolean isLegal(Move m) {
        int s = whiteToMove ? 1 : -1, type = Math.abs(sq[m.from]);
        long to = 1L << m.to;
        long taken = type == PAWN && m.to == epSquare ? 1L << (m.to - 8 * s) : to;
        long occupied = ((white | black) & ~(1L << m.from) & ~taken) | to;
        int king = type == KING ? m.to : Long.numberOfTrailingZeros(bb[6 + s * KING]);
        long alive = ~taken;
        if ((Attacks.PAWN[whiteToMove ? 0 : 1][king] & bb[6 - s * PAWN] & alive) != 0) return false;
        if ((Attacks.KNIGHT[king] & bb[6 - s * KNIGHT] & alive) != 0) return false;
        if ((Attacks.KING[king] & bb[6 - s * KING]) != 0) return false;
        long queens = bb[6 - s * QUEEN];
        if ((Attacks.bishop(king, occupied) & (bb[6 - s * BISHOP] | queens) & alive) != 0) return false;
        return (Attacks.rook(king, occupied) & (bb[6 - s * ROOK] | queens) & alive) == 0;
    }

    /** Moves that may still leave the own king in check; the search filters those itself. */
    List<Move> pseudoMoves() {
        Move[] out = new Move[256];
        int n = generate(out, false);
        return new ArrayList<Move>(java.util.Arrays.asList(out).subList(0, n));
    }

    /** Writes pseudo-legal moves (only captures and promotions if noisy) and returns how many. */
    int generate(Move[] out, boolean noisy) {
        int n = 0;
        long own = whiteToMove ? white : black, enemy = whiteToMove ? black : white, occupied = white | black;
        for (long rest = own; rest != 0; rest &= rest - 1) {
            int from = Long.numberOfTrailingZeros(rest);
            int type = Math.abs(sq[from]);
            long targets;
            switch (type) {
                case PAWN: n = pawnMoves(out, n, from, noisy); continue;
                case KNIGHT: targets = Attacks.KNIGHT[from]; break;
                case BISHOP: targets = Attacks.bishop(from, occupied); break;
                case ROOK: targets = Attacks.rook(from, occupied); break;
                case QUEEN: targets = Attacks.bishop(from, occupied) | Attacks.rook(from, occupied); break;
                default: targets = Attacks.KING[from]; if (!noisy) n = castles(out, n, from);
            }
            for (targets &= noisy ? enemy : ~own; targets != 0; targets &= targets - 1)
                out[n++] = Move.of(from, Long.numberOfTrailingZeros(targets), 0);
        }
        return n;
    }

    private int pawnMoves(Move[] out, int n, int from, boolean noisy) {
        int step = whiteToMove ? 8 : -8, next = from + step;
        if (next < 0 || next > 63) return n;
        if (sq[next] == 0 && (!noisy || next >= 56 || next < 8)) {
            n = addPawn(out, n, from, next);
            if (!noisy && from / 8 == (whiteToMove ? 1 : 6) && sq[next + step] == 0) out[n++] = Move.of(from, next + step, 0);
        }
        long enemies = whiteToMove ? black : white;
        if (epSquare >= 0) enemies |= 1L << epSquare;
        for (long t = Attacks.PAWN[whiteToMove ? 0 : 1][from] & enemies; t != 0; t &= t - 1)
            n = addPawn(out, n, from, Long.numberOfTrailingZeros(t));
        return n;
    }

    private int addPawn(Move[] out, int n, int from, int to) {
        if (to >= 56 || to < 8) for (int p = QUEEN; p >= KNIGHT; p--) out[n++] = Move.of(from, to, p);
        else out[n++] = Move.of(from, to, 0);
        return n;
    }

    private int castles(Move[] out, int n, int from) {
        int s = whiteToMove ? 1 : -1, home = whiteToMove ? 4 : 60;
        boolean enemy = !whiteToMove;
        int k = whiteToMove ? 1 : 4, q = whiteToMove ? 2 : 8;
        if (from != home || (castling & (k | q)) == 0 || attacked(home, enemy)) return n;
        if ((castling & k) != 0 && sq[home + 3] == s * ROOK && sq[home + 1] == 0 && sq[home + 2] == 0
                && !attacked(home + 1, enemy) && !attacked(home + 2, enemy))
            out[n++] = Move.of(home, home + 2, 0);
        if ((castling & q) != 0 && sq[home - 4] == s * ROOK && sq[home - 1] == 0 && sq[home - 2] == 0
                && sq[home - 3] == 0 && !attacked(home - 1, enemy) && !attacked(home - 2, enemy))
            out[n++] = Move.of(home, home - 2, 0);
        return n;
    }

    /** Returns the position after the move; this board is not changed. */
    public Board apply(Move m) {
        Board b = new Board();
        apply(m, b);
        b.materialise();
        return b;
    }

    /** Writes the position after the move into b. */
    void apply(Move m, Board b) {
        follow(b);
        int piece = sq[m.from], s = piece > 0 ? 1 : -1, type = Math.abs(piece);
        boolean capture = sq[m.to] != 0;
        if (type == PAWN && m.to == epSquare) { b.set(m.to - 8 * s, 0); capture = true; }
        b.set(m.from, 0);
        b.set(m.to, m.promotion != 0 ? s * m.promotion : piece);
        if (type == KING && m.to - m.from == 2) { b.set(m.from + 3, 0); b.set(m.from + 1, s * ROOK); }
        if (type == KING && m.from - m.to == 2) { b.set(m.from - 4, 0); b.set(m.from - 1, s * ROOK); }
        b.castling &= rights(m.from) & rights(m.to);
        b.epSquare = (type == PAWN && Math.abs(m.to - m.from) == 16) ? (m.from + m.to) / 2 : -1;
        b.halfmoveClock = (type == PAWN || capture) ? 0 : halfmoveClock + 1;
        b.whiteToMove = !whiteToMove;
    }

    /** The position with the turn passed, for null-move pruning. */
    void pass(Board b) {
        follow(b);
        b.whiteToMove = !whiteToMove;
        b.epSquare = -1;
        b.halfmoveClock = 0;
    }

    private static int rights(int square) {
        switch (square) {
            case 0: return ~2;
            case 4: return ~3;
            case 7: return ~1;
            case 56: return ~8;
            case 60: return ~12;
            case 63: return ~4;
            default: return ~0;
        }
    }

    /** Position identity for repetition detection. */
    public long key() {
        long h = pieceHash ^ (whiteToMove ? ZEXTRA[0] : 0);
        h ^= ZEXTRA[1 + castling];
        if (epSquare >= 0 && canCaptureEp()) h ^= ZEXTRA[17 + epSquare % 8];
        return h;
    }

    private boolean canCaptureEp() {
        long pawns = Attacks.PAWN[whiteToMove ? 1 : 0][epSquare] & bb[whiteToMove ? 6 + PAWN : 6 - PAWN];
        for (; pawns != 0; pawns &= pawns - 1)
            if (isLegal(Move.of(Long.numberOfTrailingZeros(pawns), epSquare, 0))) return true;
        return false;
    }

    public boolean insufficientMaterial() {
        if ((bb[6 + PAWN] | bb[6 - PAWN] | bb[6 + ROOK] | bb[6 - ROOK] | bb[6 + QUEEN] | bb[6 - QUEEN]) != 0) return false;
        return Long.bitCount(bb[6 + KNIGHT] | bb[6 - KNIGHT] | bb[6 + BISHOP] | bb[6 - BISHOP]) <= 1;
    }

    public long perft(int depth) {
        if (depth == 0) return 1;
        if (depth == 1) return legalMoves().size();
        long n = 0;
        for (Move m : legalMoves()) n += apply(m).perft(depth - 1);
        return n;
    }
}
