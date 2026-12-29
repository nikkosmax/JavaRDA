package javarda;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reader for Syzygy win/draw/loss tables (.rtbw) with up to five pieces. Results are from the side to move:
 * -2 loss, -1 loss saved by the 50-move rule, 0 draw, 1 win spoiled by the 50-move rule, 2 win.
 */
final class Syzygy {
    static final int MISSING = 100, MAX_PIECES = 5;

    private static final int[] TRIANGLE = new int[64], LOWER = new int[64], FLAP = new int[64], TWIST = new int[64];
    private static final int[][] KK = new int[10][64], BINOM = new int[8][65], PAWN_INDEX = new int[5][24];
    private static final int[][] PAWN_FACTOR = new int[5][4];
    private static final String LETTERS = " PNBRQK";

    private static int offDiagonal(int s) { return Integer.signum((s >> 3) - (s & 7)); }
    private static int transpose(int s) { return ((s >> 3) | (s << 3)) & 63; }

    static {
        for (int k = 0; k < 8; k++) {
            for (int n = 0; n <= 64; n++) {
                long v = 1;
                for (int i = 0; i < k; i++) v = v * (n - i) / (i + 1);
                BINOM[k][n] = n < k ? 0 : (int) v;
            }
        }
        // a1-d1-d4 triangle: the six squares below the diagonal first, then the diagonal.
        int[] corner = {1, 2, 3, 10, 11, 19, 0, 9, 18, 27};
        for (int s = 0; s < 64; s++) {
            int file = Math.min(s & 7, 7 - (s & 7)), rank = Math.min(s >> 3, 7 - (s >> 3));
            int folded = Math.min(rank, file) * 8 + Math.max(rank, file);
            for (int i = 0; i < 10; i++) if (corner[i] == folded) TRIANGLE[s] = i;
        }
        int below = 0;
        for (int s = 0; s < 64; s++) if (offDiagonal(s) < 0) { LOWER[s] = below; LOWER[transpose(s)] = below++; }
        for (int s = 0; s < 64; s++) if (offDiagonal(s) == 0) LOWER[s] = below++;
        for (int[] row : KK) Arrays.fill(row, -1);
        int code = 0;
        java.util.List<int[]> diagonal = new java.util.ArrayList<int[]>();
        for (int t = 0; t < 10; t++) {
            int a = corner[t];
            for (int b = 0; b < 64; b++) {
                if (Math.abs((a >> 3) - (b >> 3)) <= 1 && Math.abs((a & 7) - (b & 7)) <= 1) continue;
                if (offDiagonal(a) == 0 && offDiagonal(b) > 0) continue;
                if (offDiagonal(a) == 0 && offDiagonal(b) == 0) diagonal.add(new int[] {t, b});
                else KK[t][b] = code++;
            }
        }
        for (int[] d : diagonal) KK[d[0]][d[1]] = code++;
        for (int s = 8; s < 56; s++) {
            int f = s & 7, m = Math.min(f, 7 - f), r = (s >> 3) - 1;
            FLAP[s] = m * 6 + r;
            TWIST[s] = 47 - 12 * m - 2 * r - (f >= 4 ? 1 : 0);
        }
        for (int i = 0; i < 5; i++) {
            for (int f = 0; f < 4; f++) {
                int sum = 0;
                for (int r = 0; r < 6; r++) {
                    PAWN_INDEX[i][f * 6 + r] = sum;
                    sum += i == 0 ? 1 : BINOM[i][TWIST[(r + 1) * 8 + f]];
                }
                PAWN_FACTOR[i][f] = sum;
            }
        }
    }

    /** One compressed table: a single side to move (and, with pawns, a single leading-pawn file). */
    private static final class Pairs {
        int[] pieces, norm, factor;
        int size, single = -1, blockBits, indexBits, blocks, minLength, symbolTable;
        int offsets, indexTable, sizeTable, data, extraBlocks;
        long[] base;
        int[] length;
    }

    private static final class Table {
        final ByteBuffer big, little;
        final boolean symmetric, pawns;
        final int count;
        final int[] pawnCount = new int[2];
        boolean unique;
        Pairs[][] pairs;                        // [leading pawn file][side to move]

        Table(ByteBuffer map, String white, String black) throws IOException {
            big = map.order(ByteOrder.BIG_ENDIAN);
            little = map.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            if (little.getInt(0) != 0x5d23e871) throw new IOException("not a Syzygy WDL file");
            symmetric = white.equals(black);
            count = white.length() + black.length();
            int wp = count(white, 'P'), bp = count(black, 'P');
            pawns = wp + bp > 0;
            boolean swap = bp > 0 && (wp == 0 || bp < wp);
            pawnCount[0] = swap ? bp : wp;
            pawnCount[1] = swap ? wp : bp;
            int singles = 0;
            for (String side : new String[] {white, black})
                for (char c : "KQRBNP".toCharArray()) if (count(side, c) == 1) singles++;
            unique = singles >= 3;
            parse();
        }

        private static int count(String s, char c) {
            int n = 0;
            for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
            return n;
        }

        private int u8(int p) { return little.get(p) & 255; }
        private int u16(int p) { return little.getShort(p) & 0xffff; }

        private void parse() {
            int flags = u8(4), files = (flags & 2) != 0 ? 4 : 1, sides = (flags & 1) != 0 ? 2 : 1;
            pairs = new Pairs[files][sides];
            int p = 5;
            boolean both = pawns && pawnCount[1] > 0;
            for (int f = 0; f < files; f++) {
                for (int s = 0; s < sides; s++) {
                    int shift = 4 * s;
                    Pairs d = new Pairs();
                    int order = (u8(p) >> shift) & 15, order2 = both ? (u8(p + 1) >> shift) & 15 : 15;
                    d.pieces = new int[count];
                    for (int i = 0; i < count; i++) d.pieces[i] = (u8(p + 1 + (both ? 1 : 0) + i) >> shift) & 15;
                    layout(d, order, order2, f);
                    pairs[f][s] = d;
                }
                p += count + 1 + (both ? 1 : 0);
            }
            p += p & 1;
            for (Pairs[] file : pairs) for (Pairs d : file) p = header(d, p);
            for (Pairs[] file : pairs) for (Pairs d : file) {
                d.indexTable = p;
                if (d.single < 0) p += 6 * (int) ((d.size + (1L << d.indexBits) - 1) >> d.indexBits);
            }
            for (Pairs[] file : pairs) for (Pairs d : file) {
                d.sizeTable = p;
                if (d.single < 0) p += 2 * (d.blocks + d.extraBlocks);
            }
            for (Pairs[] file : pairs) for (Pairs d : file) {
                if (d.single >= 0) continue;
                p = (p + 63) & ~63;
                d.data = p;
                p += d.blocks << d.blockBits;
            }
        }

        /** Groups like pieces and works out the weight of each group in the position index. */
        private void layout(Pairs d, int order, int order2, int file) {
            d.norm = new int[count + 1];
            d.factor = new int[count + 1];
            int[] norm = d.norm;
            int i;
            if (!pawns) i = norm[0] = unique ? 3 : 2;
            else {
                norm[0] = pawnCount[0];
                if (pawnCount[1] > 0) norm[pawnCount[0]] = pawnCount[1];
                i = pawnCount[0] + pawnCount[1];
            }
            for (; i < count; i += norm[i])
                for (int j = i; j < count && d.pieces[j] == d.pieces[i]; j++) norm[i]++;
            i = norm[0];
            if (order2 < 15) i += norm[i];
            int free = 64 - i, f = 1;
            for (int k = 0; i < count || k == order || k == order2; k++) {
                if (k == order) {
                    d.factor[0] = f;
                    f *= pawns ? PAWN_FACTOR[norm[0] - 1][file] : unique ? 31332 : 462;
                } else if (k == order2) {
                    d.factor[norm[0]] = f;
                    f *= BINOM[norm[norm[0]]][48 - norm[0]];
                } else {
                    d.factor[i] = f;
                    f *= BINOM[norm[i]][free];
                    free -= norm[i];
                    i += norm[i];
                }
            }
            d.size = f;
        }

        /** Reads the decompression header at p and returns the position following it. */
        private int header(Pairs d, int p) {
            if ((u8(p) & 0x80) != 0) {
                d.single = u8(p + 1);
                return p + 2;
            }
            d.blockBits = u8(p + 1);
            d.indexBits = u8(p + 2);
            d.blocks = little.getInt(p + 4);
            int longest = u8(p + 8);
            d.minLength = u8(p + 9);
            int h = longest - d.minLength + 1;
            d.offsets = p + 10;
            int symbols = u16(p + 10 + 2 * h);
            d.symbolTable = p + 12 + 2 * h;
            d.length = new int[symbols];
            boolean[] done = new boolean[symbols];
            for (int s = 0; s < symbols; s++) measure(d, s, done);
            d.base = new long[h];
            for (int i = h - 2; i >= 0; i--)
                d.base[i] = (d.base[i + 1] + u16(d.offsets + 2 * i) - u16(d.offsets + 2 * i + 2)) / 2;
            for (int i = 0; i < h; i++) d.base[i] <<= 64 - d.minLength - i;
            d.extraBlocks = u8(p + 3);
            return d.symbolTable + 3 * symbols + (symbols & 1);
        }

        private int left(Pairs d, int s) {
            return ((u8(d.symbolTable + 3 * s + 1) & 15) << 8) | u8(d.symbolTable + 3 * s);
        }

        private int right(Pairs d, int s) {
            return (u8(d.symbolTable + 3 * s + 2) << 4) | (u8(d.symbolTable + 3 * s + 1) >> 4);
        }

        /** length[s] = number of values the symbol stands for, minus one. */
        private void measure(Pairs d, int s, boolean[] done) {
            if (done[s]) return;
            done[s] = true;
            int r = right(d, s);
            if (r == 0xfff) return;
            int l = left(d, s);
            measure(d, l, done);
            measure(d, r, done);
            d.length[s] = d.length[l] + d.length[r] + 1;
        }

        private long word(int p, int bytes) {
            long v = 0;
            for (int i = 0; i < bytes; i++) v = (v << 8) | (p + i < big.limit() ? big.get(p + i) & 255 : 0);
            return v;
        }

        int value(Pairs d, int index) {
            if (d.single >= 0) return d.single;
            int main = index >>> d.indexBits;
            int rest = (index & ((1 << d.indexBits) - 1)) - (1 << (d.indexBits - 1));
            int block = little.getInt(d.indexTable + 6 * main);
            rest += u16(d.indexTable + 6 * main + 4);
            while (rest < 0) rest += u16(d.sizeTable + 2 * --block) + 1;
            while (rest > u16(d.sizeTable + 2 * block)) rest -= u16(d.sizeTable + 2 * block++) + 1;
            int p = d.data + (block << d.blockBits);
            long code = word(p, 8);
            p += 8;
            int used = 0, symbol;
            while (true) {
                int i = 0;
                while (Long.compare(code + Long.MIN_VALUE, d.base[i] + Long.MIN_VALUE) < 0) i++;
                int bits = d.minLength + i;
                symbol = u16(d.offsets + 2 * i) + (int) ((code - d.base[i]) >>> (64 - bits));
                if (rest <= d.length[symbol]) break;
                rest -= d.length[symbol] + 1;
                code <<= bits;
                used += bits;
                if (used >= 32) {
                    used -= 32;
                    code |= word(p, 4) << used;
                    p += 4;
                }
            }
            while (d.length[symbol] != 0) {
                int l = left(d, symbol);
                if (rest <= d.length[l]) symbol = l;
                else {
                    rest -= d.length[l] + 1;
                    symbol = right(d, symbol);
                }
            }
            return left(d, symbol) & 255;
        }
    }

    private static volatile File[] folders = new File[0];
    private static final Map<String, Object> CACHE = new ConcurrentHashMap<String, Object>();
    private static final Object ABSENT = new Object();

    /** Folders separated by the platform's path separator; an empty string or "&lt;empty>" switches probing off. */
    static void setPath(String path) {
        CACHE.clear();
        java.util.List<File> list = new java.util.ArrayList<File>();
        if (path != null && !path.equals("<empty>"))
            for (String s : path.split(File.pathSeparator)) if (new File(s).isDirectory()) list.add(new File(s));
        folders = list.toArray(new File[0]);
    }

    static boolean enabled() { return folders.length > 0; }

    private static synchronized Object open(String white, String black) {
        String name = white + "v" + black;
        Object cached = CACHE.get(name);
        if (cached != null) return cached;
        Object result = ABSENT;
        for (File folder : folders) {
            File file = new File(folder, name + ".rtbw");
            if (!file.isFile()) continue;
            try {
                RandomAccessFile in = new RandomAccessFile(file, "r");
                try {
                    result = new Table(in.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, in.length()), white, black);
                } finally {
                    in.close();
                }
                break;
            } catch (IOException e) {
                System.out.println("info string cannot read " + file + ": " + e.getMessage());
            } catch (RuntimeException e) {
                System.out.println("info string damaged table " + file);
            }
        }
        CACHE.put(name, result);
        return result;
    }

    private static String material(Board b, int sign) {
        StringBuilder s = new StringBuilder(5);
        for (int type = Board.KING; type >= Board.PAWN; type--)
            for (int n = Long.bitCount(b.bb[6 + sign * type]); n > 0; n--) s.append(LETTERS.charAt(type));
        return s.toString();
    }

    /** The value stored in the file, which ignores what a capture could achieve. */
    private static int stored(Board b) {
        if (Long.bitCount(b.white | b.black) == 2) return 0;
        String white = material(b, 1), black = material(b, -1);
        boolean mirrored = false;
        Object o = CACHE.get(white + "v" + black);
        if (o == null) o = open(white, black);
        if (o == ABSENT) {
            o = CACHE.get(black + "v" + white);
            if (o == null) o = open(black, white);
            mirrored = true;
        }
        if (o == ABSENT) return MISSING;
        Table t = (Table) o;
        int colourFlip, squareFlip, side;
        if (t.symmetric) {
            colourFlip = b.whiteToMove ? 0 : 8;
            squareFlip = b.whiteToMove ? 0 : 56;
            side = 0;
        } else {
            colourFlip = mirrored ? 8 : 0;
            squareFlip = mirrored ? 56 : 0;
            side = b.whiteToMove == mirrored ? 1 : 0;
        }
        int[] pos = new int[MAX_PIECES];
        int n = 0, file = 0;
        if (t.pawns) {
            n = collect(b, t.pairs[0][0].pieces[0] ^ colourFlip, squareFlip, pos, 0);
            for (int i = 1; i < n; i++) if (FLAP[pos[0]] > FLAP[pos[i]]) swap(pos, 0, i);
            file = Math.min(pos[0] & 7, 7 - (pos[0] & 7));
        }
        Pairs d = t.pairs[file][side < t.pairs[file].length ? side : 0];
        while (n < t.count) n = collect(b, d.pieces[n] ^ colourFlip, t.pawns ? squareFlip : 0, pos, n);
        return t.value(d, index(t, d, pos, file)) - 2;
    }

    /** Appends the squares of every piece with this file code (white 1..6, black 9..14). */
    private static int collect(Board b, int code, int squareFlip, int[] pos, int n) {
        for (long set = b.bb[6 + ((code & 8) != 0 ? -1 : 1) * (code & 7)]; set != 0; set &= set - 1)
            pos[n++] = Long.numberOfTrailingZeros(set) ^ squareFlip;
        return n;
    }

    private static void swap(int[] a, int i, int j) {
        int x = a[i];
        a[i] = a[j];
        a[j] = x;
    }

    private static int index(Table t, Pairs d, int[] pos, int file) {
        int n = t.count;
        if ((pos[0] & 4) != 0) for (int i = 0; i < n; i++) pos[i] ^= 7;
        int i, idx;
        if (t.pawns) {
            int lead = t.pawnCount[0];
            for (int a = 1; a < lead; a++)
                for (int c = a + 1; c < lead; c++) if (TWIST[pos[a]] < TWIST[pos[c]]) swap(pos, a, c);
            idx = PAWN_INDEX[lead - 1][FLAP[pos[0]]];
            for (int a = lead - 1; a > 0; a--) idx += BINOM[lead - a][TWIST[pos[a]]];
            idx *= d.factor[0];
            i = lead;
            if (t.pawnCount[1] > 0) {
                idx += group(d, pos, i, i + t.pawnCount[1], 8);
                i += t.pawnCount[1];
            }
        } else {
            if ((pos[0] & 32) != 0) for (int a = 0; a < n; a++) pos[a] ^= 56;
            int first = 0;
            while (first < n && offDiagonal(pos[first]) == 0) first++;
            if (first < (t.unique ? 3 : 2) && offDiagonal(pos[first]) > 0)
                for (int a = 0; a < n; a++) pos[a] = transpose(pos[a]);
            if (t.unique) {
                int p = pos[1] > pos[0] ? 1 : 0, q = (pos[2] > pos[0] ? 1 : 0) + (pos[2] > pos[1] ? 1 : 0);
                if (offDiagonal(pos[0]) != 0) idx = TRIANGLE[pos[0]] * 63 * 62 + (pos[1] - p) * 62 + pos[2] - q;
                else if (offDiagonal(pos[1]) != 0)
                    idx = 6 * 63 * 62 + (pos[0] >> 3) * 28 * 62 + LOWER[pos[1]] * 62 + pos[2] - q;
                else if (offDiagonal(pos[2]) != 0)
                    idx = 6 * 63 * 62 + 4 * 28 * 62 + (pos[0] >> 3) * 7 * 28 + ((pos[1] >> 3) - p) * 28 + LOWER[pos[2]];
                else idx = 6 * 63 * 62 + 4 * 28 * 62 + 4 * 7 * 28
                        + (pos[0] >> 3) * 7 * 6 + ((pos[1] >> 3) - p) * 6 + ((pos[2] >> 3) - q);
                i = 3;
            } else {
                idx = KK[TRIANGLE[pos[0]]][pos[1]];
                i = 2;
            }
            idx *= d.factor[0];
        }
        while (i < n) {
            idx += group(d, pos, i, i + d.norm[i], 0);
            i += d.norm[i];
        }
        return idx;
    }

    /** Index contribution of the like pieces in pos[from..to). */
    private static int group(Pairs d, int[] pos, int from, int to, int skipped) {
        Arrays.sort(pos, from, to);
        int sum = 0;
        for (int m = from; m < to; m++) {
            int lower = 0;
            for (int l = 0; l < from; l++) if (pos[m] > pos[l]) lower++;
            sum += BINOM[m - from + 1][pos[m] - lower - skipped];
        }
        return sum * d.factor[from];
    }

    /** Best of the stored value and every capture, which the file format leaves to the reader. */
    private static int search(Board b, int alpha, int beta) {
        for (Move m : b.legalMoves()) {
            if (b.sq[m.to] == 0) continue;
            int v = search(b.apply(m), -beta, -alpha);
            if (v == -MISSING) return MISSING;
            v = -v;
            if (v > alpha) {
                if (v >= beta) return v;
                alpha = v;
            }
        }
        int v = stored(b);
        return v == MISSING ? MISSING : Math.max(alpha, v);
    }

    /** Drops root moves that give away the table result. Leaves the list alone if anything cannot be looked up. */
    static void keepBest(Board root, java.util.List<Move> moves) {
        if (probe(root) == MISSING) return;
        int[] value = new int[moves.size()];
        int best = -MISSING;
        for (int i = 0; i < value.length; i++) {
            int reply = probe(root.apply(moves.get(i)));
            if (reply == MISSING) return;
            value[i] = -reply;
            best = Math.max(best, value[i]);
        }
        for (int i = value.length - 1; i >= 0; i--) if (value[i] < best) moves.remove(i);
    }

    /** -2..2 for the side to move, or MISSING when the position cannot be looked up. */
    static int probe(Board b) {
        if (b.castling != 0 || Long.bitCount(b.white | b.black) > MAX_PIECES) return MISSING;
        int v = search(b, -2, 2);
        if (v == MISSING || v == -MISSING) return MISSING;
        if (b.epSquare < 0) return v;
        // The tables know nothing of en passant: add those captures here.
        int best = -3, others = 0;
        for (Move m : b.legalMoves()) {
            if (m.to != b.epSquare || Math.abs(b.sq[m.from]) != Board.PAWN) {
                others++;
                continue;
            }
            int reply = probe(b.apply(m));
            if (reply == MISSING) return MISSING;
            best = Math.max(best, -reply);
        }
        if (best == -3) return v;
        if (best >= v) return best;
        return v == 0 && others == 0 ? best : v;
    }
}
