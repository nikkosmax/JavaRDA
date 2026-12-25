package javarda;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Opening book built from the lichess-org/chess-openings tables (CC0).
 * Every line supplies opening names; only lines that start with a mainstream opening below supply moves.
 */
public final class Book {
    private static final String[] MAINSTREAM = {
        "1. e4 e5 2. Nf3 Nc6 3. Bb5", "1. e4 e5 2. Nf3 Nc6 3. Bc4 Bc5", "1. e4 e5 2. Nf3 Nc6 3. Bc4 Nf6 4. d3",
        "1. e4 e5 2. Nf3 Nc6 3. d4 exd4 4. Nxd4", "1. e4 e5 2. Nf3 Nf6",
        "1. e4 c5 2. Nf3 d6 3. d4 cxd4 4. Nxd4 Nf6 5. Nc3", "1. e4 c5 2. Nf3 Nc6 3. d4 cxd4 4. Nxd4",
        "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4", "1. e4 e6 2. d4 d5", "1. e4 c6 2. d4 d5",
        "1. d4 d5 2. c4 e6", "1. d4 d5 2. c4 c6", "1. d4 d5 2. c4 dxc4",
        "1. d4 Nf6 2. c4 e6 3. Nf3", "1. d4 Nf6 2. c4 e6 3. Nc3 Bb4", "1. d4 Nf6 2. c4 g6 3. Nc3",
        "1. c4 e5", "1. Nf3 d5 2. g3"
    };
    /** A move must appear in at least this many mainstream lines, so one-off trap lines are ignored. */
    private static final int MIN_LINES = 2;

    private final Map<Long, Map<String, Integer>> moves = new HashMap<Long, Map<String, Integer>>();
    private final Map<Long, String> names = new HashMap<Long, String>();

    /** Adds one table: tab-separated eco, name, pgn, with a header row. */
    public void load(Reader source) throws IOException {
        BufferedReader in = new BufferedReader(source);
        String row = in.readLine();
        while ((row = in.readLine()) != null) {
            String[] col = row.split("\t");
            if (col.length >= 3) add(col[1], col[2]);
        }
        in.close();
    }

    private void add(String name, String pgn) {
        boolean playable = false;
        for (String start : MAINSTREAM)
            if (pgn.equals(start) || pgn.startsWith(start + " ")) { playable = true; break; }
        Board board = Board.fromFen(Board.START);
        for (String token : pgn.split("\\s+")) {
            if (token.endsWith(".")) continue;
            Move m = parseSan(board, token);
            if (m == null) return;
            if (playable) {
                long key = board.key();
                Map<String, Integer> at = moves.get(key);
                if (at == null) moves.put(key, at = new LinkedHashMap<String, Integer>());
                Integer n = at.get(m.toString());
                at.put(m.toString(), n == null ? 1 : n + 1);
            }
            board = board.apply(m);
        }
        names.put(board.key(), name);
    }

    static Move parseSan(Board b, String san) {
        String s = san.replaceAll("[+#!?x]", "");
        List<Move> legal = b.legalMoves();
        if (s.equals("O-O") || s.equals("O-O-O")) {
            int step = s.length() == 3 ? 2 : -2;
            for (Move m : legal) if (Math.abs(b.sq[m.from]) == Board.KING && m.to - m.from == step) return m;
            return null;
        }
        int promotion = 0, eq = s.indexOf('=');
        if (eq >= 0) { promotion = "PNBRQK".indexOf(s.charAt(eq + 1)) + 1; s = s.substring(0, eq); }
        int type = Board.PAWN, begin = 0;
        if ("NBRQK".indexOf(s.charAt(0)) >= 0) { type = "PNBRQK".indexOf(s.charAt(0)) + 1; begin = 1; }
        int to = (s.charAt(s.length() - 1) - '1') * 8 + s.charAt(s.length() - 2) - 'a';
        String hint = s.substring(begin, s.length() - 2);
        for (Move m : legal) {
            if (m.to != to || m.promotion != promotion || Math.abs(b.sq[m.from]) != type) continue;
            boolean ok = true;
            for (char c : hint.toCharArray())
                if (c >= 'a' ? m.from % 8 != c - 'a' : m.from / 8 != c - '1') ok = false;
            if (ok) return m;
        }
        return null;
    }

    /** Name of the opening at this position, or null. */
    public String name(Board b) { return names.get(b.key()); }

    /** A book move chosen by popularity among the lines, or null when out of book. */
    public Move pick(Board b, Random random) {
        Map<String, Integer> at = moves.get(b.key());
        if (at == null) return null;
        int max = 0;
        for (int n : at.values()) max = Math.max(max, n);
        List<Move> choices = new ArrayList<Move>();
        List<Integer> weights = new ArrayList<Integer>();
        int total = 0, baseline = -Search.score(b, 0);
        for (Move m : b.legalMoves()) {
            Integer n = at.get(m.toString());
            if (n == null || n < MIN_LINES || n * 5 < max) continue;
            // Sanity check: refuse a book move that a short search says loses material.
            if (Search.score(b.apply(m), 3) - baseline > 150) continue;
            choices.add(m);
            weights.add(n);
            total += n;
        }
        if (total == 0) return null;
        int roll = random.nextInt(total);
        for (int i = 0; ; i++) {
            roll -= weights.get(i);
            if (roll < 0) return choices.get(i);
        }
    }
}
