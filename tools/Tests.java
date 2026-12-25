package javarda;

import java.util.List;
import java.util.Random;

/** Focused checks. Run: java -cp out/classes javarda.Tests  (after compiling this file next to the engine). */
public final class Tests {
    private static int failed, run;

    private static void check(boolean ok, String what) {
        run++;
        if (!ok) { failed++; System.out.println("FAIL " + what); }
    }

    private static void perft(String fen, int depth, long expected) {
        long got = Board.fromFen(fen).perft(depth);
        check(got == expected, "perft " + fen + " d" + depth + " got " + got);
    }

    private static Move search(String fen, int threads, int depth) {
        return new Search(new Table(16), threads).bestMove(Board.fromFen(fen), new Game().history(), depth, 5000, null);
    }

    private static boolean legal(Board b, Move m) { return m != null && b.legalMoves().contains(m); }

    public static void main(String[] args) throws Exception {
        Network.load(Tests.class.getResourceAsStream("/nn.bin"));
        // Perft: covers castling, en passant, promotion and pins.
        perft(Board.START, 5, 4865609);
        perft("r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1", 4, 4085603);
        perft("8/2p5/3p4/KP5r/1R3p1k/8/4P1P1/8 w - - 0 1", 5, 674624);
        perft("r3k2r/Pppp1ppp/1b3nbN/nP6/BBP1P3/q4N2/Pp1P2PP/R2Q1RK1 w kq - 0 1", 4, 422333);
        perft("rnbq1k1r/pp1Pbppp/2p5/8/2B5/8/PPP1NnPP/RNBQK2R w KQ - 1 8", 4, 2103487);
        perft("r4rk1/1pp1qppp/p1np1n2/2b1p1B1/2B1P1b1/P1NP1N2/1PP1QPPP/R4RK1 w - - 0 10", 4, 3894594);

        // Results
        check("Checkmate. White wins".equals(new Game(Board.fromFen("R5k1/5ppp/8/8/8/8/8/6K1 b - - 0 1")).result()), "mate");
        check("Draw by stalemate".equals(new Game(Board.fromFen("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1")).result()), "stalemate");
        check("Draw by the 50-move rule".equals(new Game(Board.fromFen("7k/8/8/8/8/8/R7/K7 w - - 100 90")).result()), "50 moves");
        check("Draw: insufficient material".equals(new Game(Board.fromFen("7k/8/8/8/8/8/8/KB6 w - - 0 1")).result()), "material");
        Game g = new Game();
        for (String m : "g1f3 g8f6 f3g1 f6g8 g1f3 g8f6 f3g1 f6g8".split(" ")) g.play(m);
        check("Draw by repetition".equals(g.result()), "repetition");

        // Search
        for (int threads : new int[] {1, 2, 8}) {
            check(String.valueOf(search("6k1/5ppp/8/8/8/8/8/R5K1 w - - 0 1", threads, 6)).equals("a1a8"), "mate in 1, " + threads);
            check(String.valueOf(search("r5k1/8/8/8/8/8/5PPP/6K1 b - - 0 1", threads, 6)).equals("a8a1"), "black mate, " + threads);
            check(String.valueOf(search("k7/8/2K5/8/8/8/8/1Q6 w - - 0 1", threads, 8)).equals("b1b7"), "queen mate, " + threads);
            check(search("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1", threads, 4) == null, "no move when stalemated");
        }
        check(!String.valueOf(search("7k/8/6K1/8/8/8/5Q2/8 w - - 0 1", 1, 8)).equals("f2f7"), "avoids stalemate");

        // Stress: many threads hammering a tiny shared table across whole games.
        Random random = new Random(7);
        Table table = new Table(1);
        int moves = 0;
        for (int game = 0; game < 6; game++) {
            Game play = new Game();
            for (int ply = 0; ply < 200 && play.result() == null; ply++) {
                Board b = play.board();
                Move m;
                if (ply < 6) { List<Move> all = b.legalMoves(); m = all.get(random.nextInt(all.size())); }
                else m = new Search(table, 8).bestMove(b, play.history(), 64, 15, null);
                if (!legal(b, m)) { check(false, "illegal move in stress game " + game + ": " + m); break; }
                play.play(m);
                moves++;
            }
        }
        check(moves > 300, "stress games played");

        // Stop interrupts a long multithreaded search promptly.
        final Search s = new Search(new Table(16), 4);
        new Thread() {
            @Override public void run() {
                try { Thread.sleep(300); } catch (InterruptedException e) { return; }
                s.stop();
            }
        }.start();
        long begin = System.currentTimeMillis();
        Move m = s.bestMove(Board.fromFen(Board.START), new Game().history(), 64, Long.MAX_VALUE, null);
        check(m != null && System.currentTimeMillis() - begin < 1500, "stop");

        // Invalid positions are refused, not searched.
        for (String bad : new String[] {"garbage", "8/8/8/8/8/8/8/8 w - - 0 1", "4k3/8/8/8/8/8/8/8 w - - 0 1",
                "4k3/8/8/8/8/8/8/4K2P w - - 0 1", "4k3/9/8/8/8/8/8/4K3 w - - 0 1", "4k3/8/8/8/8/8/8/4K3 x - - 0 1",
                "4k3/4R3/8/8/8/8/8/4K3 w - - 0 1", "4k3/8/8/8/8/8/8/4K3 w - e9 0 1", "4k3/8/8/8/8/8/8/4K3 w - - x 1"}) {
            boolean refused = false;
            try { Board.fromFen(bad); } catch (IllegalArgumentException e) { refused = true; }
            check(refused, "refuses " + bad);
        }
        check(Board.fromFen("4k3/8/8/8/8/8/8/4K3 w KQkq - 0 1").castling == 0, "drops impossible castling rights");

        System.out.println((run - failed) + "/" + run + " checks passed, " + moves + " stress moves");
        if (failed > 0) System.exit(1);
    }
}
