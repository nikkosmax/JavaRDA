package javarda;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/** Entry point: speaks UCI on standard input and output. Bad input is reported, never fatal. */
public final class Uci {
    public static final String VERSION = "JavaRDA 0.7.5";
    private static final int MAX_THREADS = 64;
    private static Game game;
    private static Search search;
    private static Thread worker;
    private static Book book;
    private static boolean ownBook = true;
    private static int hashMb = 64, threads = 1, overhead = 50;
    private static Table table;
    private static volatile boolean stopped, waiting;   // waiting: "infinite" or "ponder", no bestmove yet
    private static long ponderSoft, ponderHard;

    private static Book book() throws IOException {
        if (book == null) {
            book = new Book();
            for (char c = 'a'; c <= 'e'; c++) {
                java.io.InputStream table = Uci.class.getResourceAsStream("/openings/" + c + ".tsv");
                if (table != null) book.load(new InputStreamReader(table, "UTF-8"));
            }
        }
        return book;
    }

    public static void main(String[] args) throws IOException {
        // Load the network before the first Board; -Djavarda.net=none or a path overrides the built-in one.
        String path = System.getProperty("javarda.net");
        if (path == null) Network.load(Uci.class.getResourceAsStream("/nn.bin"));
        else if (!path.equals("none")) Network.load(new java.io.FileInputStream(path));
        game = new Game();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            String[] t = line.trim().split("\\s+");
            if (t[0].equals("quit")) break;
            try {
                command(t, line.trim());
            } catch (RuntimeException e) {
                System.out.println("info string error: " + e.getMessage());
            }
        }
        // End of input: let a search with limits finish and answer before leaving.
        if (line == null && worker != null && !waiting) join();
        halt();
    }

    private static void command(String[] t, String line) throws IOException {
        if (t[0].equals("uci")) {
            System.out.println("id name " + VERSION + "\nid author the JavaRDA project");
            System.out.println("option name OwnBook type check default true");
            System.out.println("option name Hash type spin default 64 min 1 max 8192");
            System.out.println("option name Threads type spin default 1 min 1 max " + MAX_THREADS);
            System.out.println("option name Ponder type check default false");
            System.out.println("option name Move Overhead type spin default 50 min 0 max 5000");
            System.out.println("option name Clear Hash type button");
            System.out.println("option name SyzygyPath type string default <empty>");
            System.out.println("uciok");
        } else if (t[0].equals("setoption")) {
            halt();
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            int at = lower.indexOf("name syzygypath");
            // Folder names are case sensitive, so this value is taken from the line as typed.
            if (at >= 0) {
                int value = lower.indexOf(" value ", at);
                Syzygy.setPath(value < 0 ? "" : line.substring(value + 7).trim());
            } else setOption(lower);
        } else if (t[0].equals("isready")) {
            if (ownBook) book();
            table();
            System.out.println("readyok");
        } else if (t[0].equals("ucinewgame")) {
            halt();
            game = new Game();
            if (table != null) table.clear();
        } else if (t[0].equals("position")) {
            halt();
            position(t);
        } else if (t[0].equals("go")) {
            halt();
            go(t);
        } else if (t[0].equals("stop")) {
            halt();
        } else if (t[0].equals("ponderhit")) {
            if (worker != null && waiting) {
                search.setLimits(ponderSoft, ponderHard);
                synchronized (search) { waiting = false; search.notifyAll(); }
            }
        } else if (t[0].equals("bench")) {
            halt();
            bench(t.length > 1 ? Integer.parseInt(t[1]) : 12);
        } else if (!t[0].isEmpty() && !t[0].equals("debug") && !t[0].equals("register")) {
            System.out.println("info string unknown command " + t[0]);
        }
    }

    private static final String[] BENCH = {
        Board.START,
        "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1",
        "8/2p5/3p4/KP5r/1R3p1k/8/4P1P1/8 w - - 0 1",
        "r4rk1/1pp1qppp/p1np1n2/2b1p1B1/2B1P1b1/P1NP1N2/1PP1QPPP/R4RK1 w - - 0 10",
        "r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4",
        "r1bq1rk1/pp2bppp/2n2n2/3p4/3P4/2N2N2/PP2BPPP/R1BQ1RK1 w - - 0 10",
        "2rq1rk1/pb1nbppp/1p2pn2/8/2BP4/P1N1BN2/1P2QPPP/2RR2K1 b - - 0 13",
        "8/5pk1/6p1/7p/3R3P/6P1/r4PK1/8 w - - 0 40",
        "4k3/8/4p3/3pPp2/3P1P2/2K5/8/8 w - - 0 1",
        "6k1/pp3ppp/2p2n2/3p4/3P4/2N1P3/PP3PPP/6K1 w - - 0 22",
    };

    /** Fixed-depth searches of fixed positions: node count and speed to compare builds with. */
    private static void bench(int depth) {
        long nodes = 0, cuts = 0, first = 0, millis = 0;
        for (String fen : BENCH) {
            Search s = new Search(newTable(), threads);
            Board b = Board.fromFen(fen);
            long t0 = System.nanoTime();
            Move best = s.bestMove(b, new java.util.ArrayList<Long>(), depth, Long.MAX_VALUE, null);
            long ms = (System.nanoTime() - t0) / 1000000;
            System.out.println("info string bench " + best + " nodes " + s.nodes() + " time " + ms);
            nodes += s.nodes();
            millis += ms;
            cuts += s.cutoffs()[0];
            first += s.cutoffs()[1];
        }
        System.out.println("bench depth " + depth + " nodes " + nodes + " time " + millis + " nps "
                + nodes * 1000 / Math.max(1, millis) + " firstcut " + (first * 1000 / Math.max(1, cuts)) / 10.0);
    }

    private static void setOption(String line) {
        String value = line.substring(line.lastIndexOf(' ') + 1);
        if (line.contains("name clear hash")) {
            if (table != null) table.clear();
        } else if (line.contains("name ownbook")) ownBook = value.equals("true");
        else if (line.contains("name hash")) {
            hashMb = number(value, 1, 8192, hashMb);
            table = null;
            search = null;
        } else if (line.contains("name threads")) threads = number(value, 1, MAX_THREADS, threads);
        else if (line.contains("name move overhead")) overhead = number(value, 0, 5000, overhead);
        else if (!line.contains("name ponder")) System.out.println("info string unknown option");
    }

    /** The value clamped to [min, max], or the fallback (with a message) if it is not a number. */
    private static int number(String text, int min, int max, int fallback) {
        try {
            return (int) Math.max(min, Math.min(max, Long.parseLong(text)));
        } catch (NumberFormatException e) {
            System.out.println("info string bad number " + text);
            return fallback;
        }
    }

    private static Table table() {
        if (table == null) table = newTable();
        return table;
    }

    /** A table of the requested size, or of the largest halving of it that fits in memory. */
    private static Table newTable() {
        for (int mb = hashMb; ; mb /= 2) {
            try { return new Table(mb); }
            catch (OutOfMemoryError e) {
                if (mb <= 1) throw e;
                System.out.println("info string not enough memory for " + mb + " MB hash");
            }
        }
    }

    private static void position(String[] t) {
        int i = 1;
        Game next;
        if (i < t.length && t[i].equals("startpos")) {
            next = new Game();
            i++;
        } else if (i < t.length && t[i].equals("fen")) {
            StringBuilder fen = new StringBuilder();
            for (i++; i < t.length && !t[i].equals("moves"); i++) fen.append(t[i]).append(' ');
            next = new Game(Board.fromFen(fen.toString()));     // throws, and the old position stays
        } else {
            System.out.println("info string position needs startpos or fen");
            return;
        }
        if (i < t.length && t[i].equals("moves")) {
            for (i++; i < t.length; i++) {
                if (!next.play(t[i])) { System.out.println("info string illegal move " + t[i]); break; }
            }
        }
        game = next;
    }

    private static final List<String> GO_WORDS = java.util.Arrays.asList("searchmoves", "ponder", "wtime", "btime",
            "winc", "binc", "movestogo", "depth", "nodes", "mate", "movetime", "infinite", "perft");

    private static void go(String[] t) throws IOException {
        final Board board = game.board();
        int depth = 64, movesToGo = 25, mate = 0;
        long moveTime = -1, time = -1, inc = 0, nodes = Long.MAX_VALUE;
        boolean infinite = false, ponder = false;
        final List<Move> only = new ArrayList<Move>();
        for (int i = 1; i < t.length; i++) {
            String k = t[i];
            if (k.equals("infinite")) infinite = true;
            else if (k.equals("ponder")) ponder = true;
            else if (k.equals("searchmoves")) {
                while (i + 1 < t.length && !GO_WORDS.contains(t[i + 1])) {
                    String text = t[++i];
                    for (Move m : board.legalMoves()) if (m.toString().equals(text)) only.add(m);
                }
            } else if (GO_WORDS.contains(k) && i + 1 < t.length) {
                long value;
                try {
                    value = Long.parseLong(t[++i]);
                } catch (NumberFormatException e) {
                    System.out.println("info string bad number " + t[i] + " for " + k);
                    continue;
                }
                int small = (int) Math.max(0, Math.min(1000, value));
                if (k.equals("perft")) {
                    System.out.println("Nodes searched: " + board.perft(Math.min(small, 10)));
                    return;
                }
                if (k.equals("depth")) depth = Math.max(1, Math.min(64, small));
                if (k.equals("mate")) mate = small;
                if (k.equals("nodes")) nodes = Math.max(1, value);
                if (k.equals("movetime")) moveTime = Math.max(0, value);
                if (k.equals("movestogo")) movesToGo = Math.max(1, small);
                if (k.equals(board.whiteToMove ? "wtime" : "btime")) time = value;
                if (k.equals(board.whiteToMove ? "winc" : "binc")) inc = Math.max(0, value);
            }
        }
        if (mate > 0) depth = Math.min(depth, 2 * mate + 6);
        boolean limited = depth < 64 || nodes < Long.MAX_VALUE;
        // The book is only for timed play, not analysis.
        if (ownBook && !infinite && !ponder && !limited && only.isEmpty()) {
            Move m = book().pick(board, new java.util.Random());
            if (m != null) { System.out.println("bestmove " + m); return; }
        }
        long soft, hard;
        if (moveTime >= 0) soft = hard = Math.max(1, moveTime - overhead);
        else if (time != -1) {
            long usable = Math.max(1, time - overhead);
            soft = Math.max(1, Math.min(usable, usable / movesToGo + inc * 3 / 4));
            hard = Math.max(1, Math.min(movesToGo == 1 ? usable : usable * 2 / 5, soft * 4));
        }
        else if (infinite || limited) soft = hard = Long.MAX_VALUE / 4;
        else soft = hard = 2000;

        ponderSoft = soft;
        ponderHard = hard;
        if (infinite || ponder) soft = hard = Long.MAX_VALUE / 4;
        final long softMs = soft, hardMs = hard;
        final int maxDepth = depth;
        final List<Long> history = game.history();
        final Search s = search = new Search(table(), threads);
        s.only = only;
        if (nodes < Long.MAX_VALUE) s.nodeLimit = Math.max(1, nodes / threads);
        stopped = false;
        waiting = infinite || ponder;
        worker = new Thread(new Runnable() {
            @Override public void run() {
                Move best = s.bestMove(board, history, maxDepth, softMs, hardMs, new Search.Listener() {
                    @Override public void onDepth(int d, int score, long nodes, long ms, Move m) {
                        String sc = "cp " + score;
                        if (Math.abs(score) > Search.MATE - 100) {
                            int mate = (Search.MATE - Math.abs(score) + 1) / 2;
                            sc = "mate " + (score > 0 ? mate : -mate);
                        }
                        StringBuilder out = new StringBuilder("info depth " + d + " score " + sc + " nodes " + nodes
                                + " nps " + nodes * 1000 / Math.max(1, ms) + " hashfull " + s.table().hashfull()
                                + " time " + ms + " pv");
                        for (Move step : s.line(board, m, d)) out.append(' ').append(step);
                        System.out.println(out);
                    }
                });
                synchronized (s) {      // no answer to "go infinite" or "go ponder" before "stop" or "ponderhit"
                    while (waiting && !stopped) { try { s.wait(); } catch (InterruptedException e) { break; } }
                }
                String reply = best == null ? "0000" : best.toString();
                if (best != null) {
                    List<Move> line = s.line(board, best, 2);
                    if (line.size() > 1) reply += " ponder " + line.get(1);
                }
                System.out.println("bestmove " + reply);
            }
        });
        worker.start();
    }

    private static void halt() {
        if (worker == null) return;
        search.stop();
        synchronized (search) { stopped = true; search.notifyAll(); }
        join();
    }

    private static void join() {
        try { worker.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        worker = null;
    }
}
