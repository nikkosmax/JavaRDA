package javarda;

import java.util.ArrayList;
import java.util.List;

/**
 * Iterative-deepening principal variation search with aspiration windows, run by one or more threads that
 * share a Table (Lazy SMP). One Search object serves one "go"; the Table carries knowledge to the next.
 */
public final class Search {
    public static final int MATE = 100000;
    private static final int INF = 1000000, MAX_PLY = 96, WIN = MATE - 500;
    // Tuning knobs (-Djv.name=value) for tools/tune.sh.
    private static final int RFP = Integer.getInteger("jv.rfp", 85), ASPIRATION = Integer.getInteger("jv.asp", 20);
    // Singular extensions: least depth at which to test, and how far the other moves must fall short per ply.
    private static final int SED = Integer.getInteger("jv.sed", 8), SEM = Integer.getInteger("jv.sem", 2);
    private static final double LMR_DIV = Integer.getInteger("jv.lmrdiv", 225) / 100.0;
    private static final int[][] REDUCTION = new int[64][64];
    static {
        for (int d = 1; d < 64; d++)
            for (int m = 1; m < 64; m++) REDUCTION[d][m] = (int) (0.75 + Math.log(d) * Math.log(m) / LMR_DIV);
    }

    public interface Listener { void onDepth(int depth, int score, long nodes, long millis, Move best); }

    private Table table;
    private final int threads;
    private volatile boolean stop, done;
    private long start;
    private volatile long softLimit, hardLimit;
    long nodeLimit = Long.MAX_VALUE;   // per thread
    List<Move> only;                   // "go searchmoves": restrict the root to these
    int lastScore;                     // score of the last completed depth
    private Worker[] workers;

    public Search() { this(null, 1); }

    public Search(Table table, int threads) {
        this.table = table;
        this.threads = Math.max(1, threads);
    }

    public void stop() { stop = true; }

    /** Puts a running search on the clock, counting from now ("ponderhit"). */
    void setLimits(long soft, long hard) {
        long elapsed = System.currentTimeMillis() - start;
        softLimit = elapsed + soft;
        hardLimit = elapsed + hard;
    }

    /** The expected line: the best move, then whatever the table remembers. */
    List<Move> line(Board root, Move first, int length) {
        List<Move> line = new ArrayList<Move>();
        java.util.Set<Long> seen = new java.util.HashSet<Long>();
        Board b = root;
        for (Move m = first; m != null && line.size() < length && b.legalMoves().contains(m) && seen.add(b.key()); ) {
            line.add(m);
            b = b.apply(m);
            long entry = table.probe(b.key());
            m = entry == 0 || Table.move(entry) == 0 ? null : Move.fromCode(Table.move(entry));
        }
        return line;
    }

    public Table table() { return table; }

    /** Nodes visited by all threads in the last search. */
    public long nodes() {
        long n = 0;
        if (workers != null) for (Worker w : workers) if (w != null) n += w.nodes;
        return n;
    }

    /** Beta cut-offs, and how many of them came from the first move searched: a measure of move ordering. */
    long[] cutoffs() {
        long all = 0, first = 0;
        if (workers != null) for (Worker w : workers) if (w != null) { all += w.cuts; first += w.firstCuts; }
        return new long[] {all, first};
    }

    /** Fixed-depth score of a position for the side to move; depth 0 resolves captures only. */
    static int score(Board b, int depth) {
        Search s = new Search(new Table(1), 1);
        s.hardLimit = Long.MAX_VALUE;
        Worker w = s.new Worker(0, b, new ArrayList<Long>(), depth);
        return w.negamax(w.boards[0], depth, -INF, INF, 0, false, null);
    }

    public Move bestMove(Board root, List<Long> earlier, int maxDepth, long millis, Listener listener) {
        return bestMove(root, earlier, maxDepth, millis, millis, listener);
    }

    /**
     * Returns the best move found, or null if there is no legal move. No new depth is started after about
     * soft milliseconds; the search is cut off at hard milliseconds.
     */
    public Move bestMove(Board root, List<Long> earlier, int maxDepth, long soft, long hard, Listener listener) {
        start = System.currentTimeMillis();
        softLimit = soft;
        hardLimit = hard;
        done = false;
        if (root.legalMoves().isEmpty()) return null;
        if (table == null) table = new Table(16);
        table.newSearch();
        int limit = Math.max(1, Math.min(maxDepth, MAX_PLY - 32));
        workers = new Worker[threads];
        for (int i = 0; i < threads; i++) workers[i] = new Worker(i, root, earlier, limit);
        Thread[] helpers = new Thread[threads - 1];
        for (int i = 1; i < threads; i++) {
            final Worker w = workers[i];
            helpers[i - 1] = new Thread(null, new Runnable() {
                @Override public void run() { w.iterate(null); }
            }, "javarda-" + i, 4L << 20);
            helpers[i - 1].start();
        }
        try {
            workers[0].iterate(listener);
        } finally {
            done = true;
            for (Thread t : helpers) {
                boolean interrupted = false;
                while (true) {
                    try { t.join(); break; } catch (InterruptedException e) { interrupted = true; }
                }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        // A helper that finished a deeper iteration with a score at least as good is the better witness.
        Worker best = workers[0];
        for (Worker w : workers)
            if (w.completed > best.completed && w.bestScore >= best.bestScore) best = w;
        lastScore = best.bestScore;
        return best.bestMove;
    }

    private static final class Aborted extends RuntimeException {
        private static final long serialVersionUID = 1L;
        @Override public synchronized Throwable fillInStackTrace() { return this; }
    }

    /** Everything one thread owns. */
    private final class Worker {
        final int id, maxDepth;
        final Board[] boards = new Board[MAX_PLY + 2];
        private final Move[][] lists = new Move[MAX_PLY + 2][256];
        private final int[][] ranks = new int[MAX_PLY + 2][256];
        private final Move[][] quiets = new Move[MAX_PLY + 2][64];
        private final Move[][] killers = new Move[MAX_PLY + 2][2];
        private final Move[][] counters = new Move[13][64];
        private final int[] evals = new int[MAX_PLY + 2];
        private final int[] excluded = new int[MAX_PLY + 2];    // move left out by a singularity test
        private int rootDepth;
        private final long[] keys;          // game history followed by the current line
        private int keyCount;
        private final List<Move> rootMoves;
        long nodes, cuts, firstCuts;
        private final int[] played = new int[MAX_PLY + 4];     // (piece + 6) * 64 + target of the move at each ply
        int completed, bestScore;
        Move bestMove;
        private boolean canAbort;

        Worker(int id, Board root, List<Long> earlier, int maxDepth) {
            this.id = id;
            this.maxDepth = maxDepth;
            for (int i = 0; i < boards.length; i++) boards[i] = new Board();
            root.copyInto(boards[0]);
            keys = new long[earlier.size() + MAX_PLY + 4];
            for (long k : earlier) keys[keyCount++] = k;
            rootMoves = root.legalMoves();
            if (only != null && !only.isEmpty()) rootMoves.retainAll(only);
            if (Syzygy.enabled()) Syzygy.keepBest(root, rootMoves);
            int n = 0;
            for (Move m : rootMoves) lists[0][n++] = m;
            rate(boards[0], 0, n, 0, null);
            for (int i = 0; i < n; i++) rootMoves.set(i, pick(0, i, n));
            bestMove = rootMoves.isEmpty() ? null : rootMoves.get(0);
        }

        void iterate(Listener listener) {
            int base = keyCount, score = 0, stable = 0;
            try {
                for (int depth = 1 + (id & 1); depth <= maxDepth; depth++) {
                    canAbort = id > 0 || depth > 1;               // the main thread always finishes depth 1
                    int window = depth >= 5 ? ASPIRATION : INF;
                    int alpha = Math.max(-INF, score - window), beta = Math.min(INF, score + window);
                    Move before = bestMove;
                    while (true) {
                        score = root(depth, alpha, beta);
                        if (score <= alpha) { beta = (alpha + beta) / 2; alpha = Math.max(-INF, score - window); }
                        else if (score >= beta) beta = Math.min(INF, score + window);
                        else break;
                        window *= 2;
                        if (window > 800) { alpha = -INF; beta = INF; }
                    }
                    completed = depth;
                    int drop = bestScore - score;
                    bestScore = score;
                    stable = bestMove == before ? stable + 1 : 0;
                    long elapsed = System.currentTimeMillis() - start;
                    if (listener != null) listener.onDepth(depth, score, Search.this.nodes(), elapsed, bestMove);
                    if (stop || done || Math.abs(score) > WIN && depth >= 2 * (MATE - Math.abs(score)) + 4) break;
                    if (id == 0 && softLimit < hardLimit) {
                        // Spend less on a settled choice, more when the move keeps changing or the score falls.
                        double factor = stable >= 5 ? 0.6 : stable >= 2 ? 0.85 : 1.3;
                        if (drop > 30 && depth > 5) factor *= 1.5;
                        if (elapsed >= softLimit * factor * 0.6 || rootMoves.size() == 1 && depth >= 4) break;
                    }
                }
            } catch (Aborted e) {
                keyCount = base;
            }
        }

        private int root(int depth, int alpha, int beta) {
            rootDepth = depth;
            Board b = boards[0];
            boolean check = b.inCheck(b.whiteToMove);
            keys[keyCount++] = b.key();
            int best = -INF, bestCode = 0, original = alpha;
            for (int i = 0; i < rootMoves.size(); i++) {
                Move m = rootMoves.get(i);
                Board child = boards[1];
                boolean quiet = isQuiet(b, m);
                b.apply(m, child);
                played[1] = (child.sq[m.to] + 6) * 64 + m.to;
                int score;
                if (i == 0) {
                    score = -negamax(child, depth - 1 + (check ? 1 : 0), -beta, -alpha, 1, true, m);
                } else {
                    int next = depth - 1 + (check ? 1 : 0);
                    int cut = quiet && !check && depth >= 3 && i >= 4 && !child.inCheck(child.whiteToMove)
                            ? Math.min(next - 1, REDUCTION[Math.min(depth, 63)][Math.min(i, 63)] - 1) : 0;
                    score = -negamax(child, next - Math.max(0, cut), -alpha - 1, -alpha, 1, true, m);
                    if (score > alpha && cut > 0) score = -negamax(child, next, -alpha - 1, -alpha, 1, true, m);
                    if (score > alpha && score < beta) score = -negamax(child, next, -beta, -alpha, 1, true, m);
                }
                if (score > best) best = score;
                if (score > alpha) {
                    alpha = score;
                    bestMove = m;                  // valid even if this depth is cut off later
                    bestCode = m.code;
                    rootMoves.remove(i);
                    rootMoves.add(0, m);
                    if (alpha >= beta) break;
                }
            }
            keyCount--;
            table.store(b.key(), bestCode, best, 0, depth,
                    best >= beta ? Table.LOWER : best > original ? Table.EXACT : Table.UPPER);
            return best;
        }

        private void tick() {
            nodes++;
            if (canAbort && (done || stop || nodes >= nodeLimit
                    || (nodes & 511) == 0 && System.currentTimeMillis() - start >= hardLimit)) throw new Aborted();
        }

        private boolean repeated(long key, int halfmoves) {
            for (int i = keyCount - 2, back = 2; i >= 0 && back <= halfmoves; i -= 2, back += 2)
                if (keys[i] == key) return true;
            return false;
        }

        int negamax(Board b, int depth, int alpha, int beta, int ply, boolean nullAllowed, Move previous) {
            boolean check = b.inCheck(b.whiteToMove);
            if (check && ply < MAX_PLY - 32) depth = Math.max(depth, 0) + (depth <= 1 ? 1 : 0);
            if (depth <= 0 || ply >= MAX_PLY - 2) return quiesce(b, alpha, beta, ply);
            tick();
            long key = b.key();
            if (ply > 0) {
                if (repeated(key, b.halfmoveClock) || b.insufficientMaterial()) return 0;
                if (b.halfmoveClock >= 100) return check && b.legalMoves().isEmpty() ? -MATE + ply : 0;
                alpha = Math.max(alpha, -MATE + ply);          // no line can beat a shorter mate
                beta = Math.min(beta, MATE - ply - 1);
                if (alpha >= beta) return alpha;
            }
            boolean pv = beta - alpha > 1;

            // Table positions are looked up right after a capture or pawn move, when the 50-move count is zero.
            if (ply > 0 && excluded[ply] == 0 && b.halfmoveClock == 0 && Syzygy.enabled()) {
                int result = Syzygy.probe(b);
                // Below the mate scores, so that a real mate is still preferred.
                if (result != Syzygy.MISSING) return result == 2 ? WIN - 1000 - ply : result == -2 ? -WIN + 1000 + ply : result;
            }

            final int skip = excluded[ply];
            long entry = table.probe(key);
            int tableMove = 0, tableScore = 0;
            if (entry != 0) {
                tableMove = Table.move(entry);
                tableScore = fromTable(Table.score(entry), ply);
                if (!pv && skip == 0 && Table.depth(entry) >= depth && b.halfmoveClock < 90) {
                    int bound = Table.bound(entry);
                    if (bound == Table.EXACT || bound == Table.LOWER && tableScore >= beta
                            || bound == Table.UPPER && tableScore <= alpha) return tableScore;
                }
            }

            int raw = check ? -INF : entry != 0 && Table.eval(entry) > -16000 ? Table.eval(entry) : Evaluator.evaluate(b);
            int eval = check ? -INF : corrected(b, raw);
            evals[ply] = eval;
            boolean improving = !check && ply >= 2 && eval > evals[ply - 2];
            if (!pv && !check && skip == 0 && Math.abs(beta) < WIN) {
                int estimate = eval;
                if (entry != 0 && Table.bound(entry) != (tableScore > eval ? Table.UPPER : Table.LOWER)
                        && Math.abs(tableScore) < WIN) estimate = tableScore;
                if (depth <= 6 && estimate - RFP * (depth - (improving ? 1 : 0)) >= beta) return estimate;
                if (depth <= 2 && estimate + 250 * depth <= alpha) {
                    int s = quiesce(b, alpha, beta, ply);
                    if (s <= alpha) return s;
                }
                // Null move: if passing still beats beta, this line is too good to search fully.
                if (nullAllowed && depth >= 3 && estimate >= beta && eval >= beta && hasPieces(b)) {
                    int cut = 3 + depth / 4 + Math.min(2, (estimate - beta) / 200);
                    b.pass(boards[ply + 1]);
                    played[ply + 1] = -1;
                    keys[keyCount++] = key;
                    int s = -negamax(boards[ply + 1], depth - 1 - cut, -beta, -beta + 1, ply + 1, false, null);
                    keyCount--;
                    if (s >= beta) return s >= WIN ? beta : s;
                }
            }
            if (tableMove == 0 && depth >= 4) depth--;   // unknown position: look shallower first

            // Singular extension: if every other move falls well short of the stored one, search that one deeper.
            int extension = 0;
            if (ply > 0 && skip == 0 && depth >= SED && tableMove != 0 && ply < 2 * rootDepth
                    && Table.depth(entry) >= depth - 3 && Table.bound(entry) != Table.UPPER && Math.abs(tableScore) < WIN) {
                int bar = tableScore - SEM * depth;
                excluded[ply] = tableMove;
                int s = negamax(b, (depth - 1) / 2, bar - 1, bar, ply, false, previous);
                excluded[ply] = 0;
                if (s < bar) extension = 1;
                else if (bar >= beta) return bar;                  // several moves beat beta: stop here
            }

            Move[] list = lists[ply];
            int count = b.generate(list, false);
            rate(b, ply, count, tableMove, previous);
            keys[keyCount++] = key;
            int best = -INF, bestCode = 0, searched = 0, quietCount = 0, original = alpha;
            for (int i = 0; i < count; i++) {
                Move m = pick(ply, i, count);
                if (m.code == skip && skip != 0 || !b.isLegal(m)) continue;
                boolean quiet = isQuiet(b, m);
                boolean prunable = !check && ply > 0 && best > -WIN && !pv;
                if (prunable && !quiet && depth <= 5 && ranks[ply][i] < 0 && !see(b, m, -90 * depth)) continue;
                Board child = boards[ply + 1];
                b.apply(m, child);
                boolean gives = child.inCheck(child.whiteToMove);
                int stat = quiet ? quietScore(b, ply, m) : 0;
                if (prunable && quiet && !gives) {
                    if (depth <= 5 && quietCount >= (3 + depth * depth) / (improving ? 1 : 2) + 1) continue;
                    if (depth <= 5 && searched > 0 && eval + 120 + 90 * depth <= alpha) continue;
                    if (depth <= 5 && !see(b, m, -50 * depth)) continue;
                }
                played[ply + 1] = (child.sq[m.to] + 6) * 64 + m.to;
                int s, next = depth - 1;
                if (searched == 0) {
                    s = -negamax(child, next + (m.code == tableMove ? extension : 0), -beta, -alpha, ply + 1, true, m);
                } else {
                    int cut = 0;
                    if (quiet && depth >= 3 && searched >= (pv ? 3 : 2)) {
                        cut = REDUCTION[Math.min(depth, 63)][Math.min(searched, 63)];
                        if (pv) cut--;
                        if (!improving) cut++;
                        if (gives || check) cut--;
                        if (m == killers[ply][0] || m == killers[ply][1]) cut--;
                        cut -= stat / 14000;
                        cut = Math.max(0, Math.min(cut, next - 1));
                    }
                    s = -negamax(child, next - cut, -alpha - 1, -alpha, ply + 1, true, m);
                    if (s > alpha && cut > 0) s = -negamax(child, next, -alpha - 1, -alpha, ply + 1, true, m);
                    if (s > alpha && s < beta) s = -negamax(child, next, -beta, -alpha, ply + 1, true, m);
                }
                searched++;
                if (s > best) best = s;
                if (s > alpha) { alpha = s; bestCode = m.code; }
                if (alpha >= beta) {
                    cuts++;
                    if (searched == 1) firstCuts++;
                    if (quiet) reward(b, ply, m, depth, quietCount, previous);
                    rewardCapture(b, ply, i, quiet ? null : m, depth);
                    break;
                }
                if (quiet && quietCount < 64) quiets[ply][quietCount++] = m;
            }
            keyCount--;
            if (searched == 0) return skip != 0 ? alpha : check ? -MATE + ply : 0;
            // Learn from this node unless a capture decided it or the bound says nothing about the error.
            if (skip == 0 && !check && Math.abs(best) < WIN
                    && (bestCode == 0 || isQuiet(b, Move.fromCode(bestCode)))
                    && !(best >= beta && best <= eval) && !(best <= original && best >= eval))
                learn(b, best - eval, depth);
            if (skip == 0) table.store(key, bestCode, toTable(best, ply), check ? -16000 : raw, depth,
                    best >= beta ? Table.LOWER : best > original ? Table.EXACT : Table.UPPER);
            return best;
        }

        /** Index of a pair of piece sets in a correction table. */
        private int mix(long x, long y) {
            long h = x * 0x9E3779B97F4A7C15L ^ y * 0xC2B2AE3D27D4EB4FL;
            return (int) ((h ^ h >>> 29) >>> 20) & 16383;
        }

        private int pawnIndex(Board b) { return mix(b.bb[6 + Board.PAWN], b.bb[6 - Board.PAWN]); }

        /** Where one side's pieces other than pawns stand; side is 1 for white, -1 for black. */
        private int pieceIndex(Board b, int side) {
            long minors = b.bb[6 + side * Board.KNIGHT] * 3 + b.bb[6 + side * Board.BISHOP] * 5;
            long majors = b.bb[6 + side * Board.ROOK] * 7 + b.bb[6 + side * Board.QUEEN] * 11 + b.bb[6 + side * Board.KING] * 13;
            return mix(minors, majors);
        }

        private int corrected(Board b, int eval) {
            int stm = b.whiteToMove ? 1 : 0;
            int sum = table.correction[stm][pawnIndex(b)] + table.correction[2 + stm][pieceIndex(b, 1)]
                    + table.correction[4 + stm][pieceIndex(b, -1)];
            return eval + sum / 512;
        }

        private void learn(Board b, int error, int depth) {
            int stm = b.whiteToMove ? 1 : 0, weight = Math.min(depth + 1, 16);
            int target = Math.max(-256, Math.min(256, error)) * 256;
            blend(table.correction[stm], pawnIndex(b), target, weight);
            blend(table.correction[2 + stm], pieceIndex(b, 1), target, weight);
            blend(table.correction[4 + stm], pieceIndex(b, -1), target, weight);
        }

        private void blend(int[] row, int i, int target, int weight) {
            row[i] = Math.max(-64 * 256, Math.min(64 * 256, (row[i] * (256 - weight) + target * weight) / 256));
        }

        /** Captures and promotions only, or every reply when in check. */
        private int quiesce(Board b, int alpha, int beta, int ply) {
            tick();
            if (b.insufficientMaterial()) return 0;
            if (ply >= MAX_PLY) return Evaluator.evaluate(b);
            long key = b.key();
            long entry = table.probe(key);
            int tableMove = 0;
            if (entry != 0) {
                tableMove = Table.move(entry);
                int s = fromTable(Table.score(entry), ply), bound = Table.bound(entry);
                if (beta - alpha == 1 && (bound == Table.EXACT || bound == Table.LOWER && s >= beta
                        || bound == Table.UPPER && s <= alpha)) return s;
            }
            boolean check = ply < MAX_PLY - 24 && b.inCheck(b.whiteToMove);
            int stand = -INF, best = -MATE + ply, original = alpha, bestCode = 0;
            int raw = -16000;
            if (!check) {
                raw = entry != 0 && Table.eval(entry) > -16000 ? Table.eval(entry) : Evaluator.evaluate(b);
                stand = corrected(b, raw);
                if (stand >= beta) return stand;
                if (stand > alpha) alpha = stand;
                best = stand;
            }
            Move[] list = lists[ply];
            int count = b.generate(list, !check);
            rate(b, ply, count, tableMove, null);
            for (int i = 0; i < count; i++) {
                Move m = pick(ply, i, count);
                if (!check) {
                    if (ranks[ply][i] < 0) break;                       // only losing captures remain
                    if (m.promotion == 0 && stand + Evaluator.VALUE[Math.abs(b.sq[m.to])] + 300 <= alpha
                            && b.sq[m.to] != 0) continue;
                }
                if (!b.isLegal(m)) continue;
                b.apply(m, boards[ply + 1]);
                played[ply + 1] = (boards[ply + 1].sq[m.to] + 6) * 64 + m.to;
                int s = -quiesce(boards[ply + 1], -beta, -alpha, ply + 1);
                if (s > best) best = s;
                if (s > alpha) { alpha = s; bestCode = m.code; }
                if (alpha >= beta) break;
            }
            table.store(key, bestCode, toTable(best, ply), raw, 0,
                    best >= beta ? Table.LOWER : best > original ? Table.EXACT : Table.UPPER);
            return best;
        }

        private void rate(Board b, int ply, int count, int tableMove, Move previous) {
            Move[] list = lists[ply];
            int[] rank = ranks[ply];
            Move counter = previous == null ? null : counters[b.sq[previous.to] + 6][previous.to];
            for (int i = 0; i < count; i++) {
                Move m = list[i];
                if (m.code == tableMove && tableMove != 0) rank[i] = 1 << 30;
                else if (!isQuiet(b, m)) {
                    int victim = b.sq[m.to] != 0 ? Math.abs(b.sq[m.to]) : m.promotion == 0 ? Board.PAWN : 0;
                    int order = Evaluator.VALUE[victim] * 16 + Evaluator.VALUE[m.promotion] - Math.abs(b.sq[m.from]);
                    boolean good = (m.promotion == 0 || m.promotion == Board.QUEEN) && see(b, m, 0);
                    order += table.captures[captureIndex(b, m)] / 8;
                    rank[i] = (good ? 1 << 28 : -(1 << 28)) + order;
                } else if (m == killers[ply][0]) rank[i] = 1 << 27;
                else if (m == killers[ply][1]) rank[i] = 1 << 26;
                else if (m == counter) rank[i] = 1 << 25;
                else rank[i] = quietScore(b, ply, m) + (id == 0 ? 0 : (m.code * id * 31) & 63);
            }
        }

        private int quietScore(Board b, int ply, Move m) {
            int to = (b.sq[m.from] + 6) * 64 + m.to, score = table.history[b.sq[m.from] + 6][m.to];
            if (ply >= 1 && played[ply] >= 0) score += table.continuation[played[ply] * 832 + to];
            if (ply >= 2 && played[ply - 1] >= 0) score += table.continuation[played[ply - 1] * 832 + to];
            return score;
        }

        private int captureIndex(Board b, Move m) {
            return ((b.sq[m.from] + 6) * 64 + m.to) * 7 + Math.abs(b.sq[m.to]);
        }

        /** Rewards the capture that cut off (if any) and marks down the captures tried before it. */
        private void rewardCapture(Board b, int ply, int index, Move best, int depth) {
            int bonus = Math.min(depth * depth * 16, 1600);
            if (best != null) gravity(table.captures, captureIndex(b, best), bonus);
            for (int j = 0; j < index; j++) {
                Move m = lists[ply][j];
                if (!isQuiet(b, m)) gravity(table.captures, captureIndex(b, m), -bonus);
            }
        }

        private void gravity(int[] table, int i, int bonus) {
            table[i] += bonus - table[i] * Math.abs(bonus) / 16384;
        }

        /** Moves the highest-ranked remaining move to position i and returns it. */
        private Move pick(int ply, int i, int count) {
            Move[] list = lists[ply];
            int[] rank = ranks[ply];
            int top = i;
            for (int j = i + 1; j < count; j++) if (rank[j] > rank[top]) top = j;
            Move m = list[top];
            list[top] = list[i];
            list[i] = m;
            int r = rank[top];
            rank[top] = rank[i];
            rank[i] = r;
            return m;
        }

        private void reward(Board b, int ply, Move m, int depth, int tried, Move previous) {
            if (killers[ply][0] != m) { killers[ply][1] = killers[ply][0]; killers[ply][0] = m; }
            if (previous != null) counters[b.sq[previous.to] + 6][previous.to] = m;
            int bonus = Math.min(depth * depth * 16, 1600);
            adjust(b, m, bonus);
            for (int i = 0; i < tried; i++) adjust(b, quiets[ply][i], -bonus);
            for (int back = 0; back < 2 && ply - back >= 1; back++) {
                int from = played[ply - back];
                if (from < 0) continue;
                gravity(table.continuation, from * 832 + (b.sq[m.from] + 6) * 64 + m.to, bonus);
                for (int i = 0; i < tried; i++) {
                    Move q = quiets[ply][i];
                    gravity(table.continuation, from * 832 + (b.sq[q.from] + 6) * 64 + q.to, -bonus);
                }
            }
        }

        private void adjust(Board b, Move m, int bonus) {
            int[] row = table.history[b.sq[m.from] + 6];
            row[m.to] += bonus - row[m.to] * Math.abs(bonus) / 16384;
        }
    }

    private static int toTable(int s, int ply) { return s > WIN ? s + ply : s < -WIN ? s - ply : s; }
    private static int fromTable(int s, int ply) { return s > WIN ? s - ply : s < -WIN ? s + ply : s; }

    private static boolean isQuiet(Board b, Move m) {
        return b.sq[m.to] == 0 && m.promotion == 0 && !(m.to == b.epSquare && Math.abs(b.sq[m.from]) == Board.PAWN);
    }

    private static boolean hasPieces(Board b) {
        int s = b.whiteToMove ? 1 : -1;
        return (b.bb[6 + s * Board.KNIGHT] | b.bb[6 + s * Board.BISHOP] | b.bb[6 + s * Board.ROOK]
                | b.bb[6 + s * Board.QUEEN]) != 0;
    }

    private static final int[] SEE_VALUE = {0, 100, 320, 330, 500, 900, 20000};

    /** Static exchange evaluation: does the capture sequence on m.to gain at least threshold? */
    static boolean see(Board b, Move m, int threshold) {
        if (m.promotion != 0 || Math.abs(b.sq[m.from]) == Board.KING) return true;
        int to = m.to;
        int balance = SEE_VALUE[Math.abs(b.sq[to])] - threshold;
        if (balance < 0) return false;
        balance = SEE_VALUE[Math.abs(b.sq[m.from])] - balance;
        if (balance <= 0) return true;
        long occupied = (b.white | b.black) & ~(1L << m.from) & ~(1L << to);
        long diagonal = b.bb[6 + Board.BISHOP] | b.bb[6 - Board.BISHOP] | b.bb[6 + Board.QUEEN] | b.bb[6 - Board.QUEEN];
        long straight = b.bb[6 + Board.ROOK] | b.bb[6 - Board.ROOK] | b.bb[6 + Board.QUEEN] | b.bb[6 - Board.QUEEN];
        long attackers = Attacks.PAWN[1][to] & b.bb[6 + Board.PAWN] | Attacks.PAWN[0][to] & b.bb[6 - Board.PAWN]
                | Attacks.KNIGHT[to] & (b.bb[6 + Board.KNIGHT] | b.bb[6 - Board.KNIGHT])
                | Attacks.KING[to] & (b.bb[6 + Board.KING] | b.bb[6 - Board.KING])
                | Attacks.bishop(to, occupied) & diagonal | Attacks.rook(to, occupied) & straight;
        int side = b.whiteToMove ? -1 : 1;                    // who recaptures next
        boolean winning = true;
        while (true) {
            attackers &= occupied;
            long mine = attackers & (side > 0 ? b.white : b.black);
            if (mine == 0) break;
            int type = Board.PAWN;
            while (type < Board.KING && (mine & b.bb[6 + side * type]) == 0) type++;
            winning = !winning;
            if (type == Board.KING) return (attackers & (side > 0 ? b.black : b.white)) != 0 ? !winning : winning;
            balance = SEE_VALUE[type] - balance;
            if (balance < (winning ? 1 : 0)) break;
            occupied &= ~Long.lowestOneBit(mine & b.bb[6 + side * type]);
            attackers |= Attacks.bishop(to, occupied) & diagonal | Attacks.rook(to, occupied) & straight;
            side = -side;
        }
        return winning;
    }
}
