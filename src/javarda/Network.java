package javarda;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Small efficiently updatable network: 768 piece-square inputs seen from each side, one hidden layer
 * with clipped ReLU, and one output per bucket, chosen by how many pieces are on the board. Trained only on JavaRDA's own games (see tools/).
 */
public final class Network {
    static Network active;
    private static final int QA = 255, QB = 64, SCALE = 400;

    private final int size;
    private final int[][] weights;           // [input][hidden]
    private final int[] bias;
    private final int[][] outputUs, outputThem;   // [bucket][hidden]: side to move, then the other side
    private final int[] outputBias;               // [bucket]
    private final int buckets;
    private final float blend;               // share of the network; the rest is the hand-written evaluation

    private Network(DataInputStream in) throws IOException {
        // The first word is the hidden size; its upper half holds the bucket count, left at 0 for a single output.
        int shape = in.readInt();
        size = shape & 0xffff;
        buckets = Math.max(1, shape >>> 16);
        blend = in.readFloat();
        weights = new int[768][size];
        bias = new int[size];
        outputUs = new int[buckets][size];
        outputThem = new int[buckets][size];
        outputBias = new int[buckets];
        for (int[] row : weights) for (int i = 0; i < size; i++) row[i] = in.readShort();
        for (int i = 0; i < size; i++) bias[i] = in.readShort();
        for (int k = 0; k < buckets; k++) {
            for (int i = 0; i < size; i++) outputUs[k][i] = in.readShort();
            for (int i = 0; i < size; i++) outputThem[k][i] = in.readShort();
        }
        long reach = 0;
        for (int k = 0; k < buckets; k++) {
            outputBias[k] = in.readInt();
            reach = 0;
            for (int i = 0; i < size; i++) reach += (Math.abs(outputUs[k][i]) + Math.abs(outputThem[k][i])) * (long) QA;
            if (reach > Integer.MAX_VALUE) throw new IOException("output weights too large");
        }
    }

    /** Call before creating any Board. Passing null switches the network off. */
    public static void load(InputStream source) throws IOException {
        if (source == null) { active = null; return; }
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(source));
        try {
            active = new Network(in);
        } finally {
            in.close();
        }
    }

    void refresh(Board b) {
        b.accWhite = bias.clone();
        b.accBlack = bias.clone();
        for (int s = 0; s < 64; s++) if (b.sq[s] != 0) update(b, b.sq[s], s, 1);
    }

    void update(Board b, int piece, int square, int sign) {
        int type = Math.abs(piece) - 1;
        int[] w = weights[((piece > 0 ? 0 : 6) + type) * 64 + square];
        int[] k = weights[((piece < 0 ? 0 : 6) + type) * 64 + (square ^ 56)];
        int[] a = b.accWhite, c = b.accBlack;
        for (int i = 0; i < size; i++) {
            a[i] += sign * w[i];
            c[i] += sign * k[i];
        }
    }

    /** to = from plus the listed piece changes, one pass over each accumulator. */
    void apply(Board from, Board to, int[] changed, int count) {
        for (int view = 0; view < 2; view++) {
            int[] a = view == 0 ? from.accWhite : from.accBlack, out = view == 0 ? to.accWhite : to.accBlack;
            if (count == 2) {                                   // quiet move: one removed, one added
                int[] x = row(changed[0], view), y = row(changed[1], view);
                if ((changed[0] & 1) == 0 && (changed[1] & 1) == 1) {
                    for (int i = 0; i < size; i++) out[i] = a[i] - x[i] + y[i];
                    continue;
                }
            }
            System.arraycopy(a, 0, out, 0, size);
            for (int c = 0; c < count; c++) {
                int[] w = row(changed[c], view);
                if ((changed[c] & 1) != 0) for (int i = 0; i < size; i++) out[i] += w[i];
                else for (int i = 0; i < size; i++) out[i] -= w[i];
            }
        }
    }

    private int[] row(int change, int view) {
        int piece = change / 128 - 6, square = (change & 127) >> 1, type = Math.abs(piece) - 1;
        if (view == 0) return weights[((piece > 0 ? 0 : 6) + type) * 64 + square];
        return weights[((piece < 0 ? 0 : 6) + type) * 64 + (square ^ 56)];
    }

    private static int half(int[] acc, int[] out, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += Math.max(0, Math.min(QA, acc[i])) * out[i];
        return sum;
    }

    /** Centipawns for the side to move, blended with the hand-written score when blend is below 1. */
    int evaluate(Board b) {
        b.materialise();
        int[] us = b.whiteToMove ? b.accWhite : b.accBlack, them = b.whiteToMove ? b.accBlack : b.accWhite;
        // Plain int sums over two arrays, a shape the JIT can turn into vector instructions. The constructor
        // checks that they cannot overflow.
        int k = buckets == 1 ? 0
                : Math.max(0, Math.min(buckets - 1, (Long.bitCount(b.white | b.black) - 2) * buckets / 32));
        long sum = (long) outputBias[k] + half(us, outputUs[k], size) + half(them, outputThem[k], size);
        int net = (int) (sum * SCALE / (QA * QB));
        return blend >= 1 ? net : (int) (blend * net + (1 - blend) * Evaluator.handWritten(b));
    }
}
