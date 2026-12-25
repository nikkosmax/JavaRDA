package javarda;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Self-play training data. Usage: DataGen out.bin minutes seed [net.bin]
 * Record: piece count, one short per piece (colour-type * 64 + square), side to move,
 * search score and game result, both from White's point of view.
 */
public final class DataGen {
    public static void main(String[] args) throws IOException {
        if (args.length > 3) Network.load(new java.io.FileInputStream(args[3]));
        long end = System.currentTimeMillis() + (long) (Double.parseDouble(args[1]) * 60000);
        Random random = new Random(Long.parseLong(args[2]));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(args[0])));
        Table table = new Table(16);
        while (System.currentTimeMillis() < end) {
            Game game = new Game();
            table.clear();
            int opening = 6 + random.nextInt(4);
            for (int i = 0; i < opening && game.result() == null; i++) {
                List<Move> legal = game.board().legalMoves();
                game.play(legal.get(random.nextInt(legal.size())));
            }
            if (game.result() != null || Math.abs(Search.score(game.board(), 4)) > 250) continue;
            List<byte[]> positions = new ArrayList<byte[]>();
            int result = 0, winning = 0;
            for (int ply = 0; ply < 300 && game.result() == null; ply++) {
                Board b = game.board();
                Search search = new Search(table, 1);
                search.nodeLimit = 6000;
                Move m = search.bestMove(b, game.history(), 20, 1000, null);
                int score = b.whiteToMove ? search.lastScore : -search.lastScore;
                winning = Math.abs(score) > 1200 ? winning + 1 : 0;
                if (winning >= 6) { result = score > 0 ? 1 : -1; break; }
                // Only quiet positions: the network judges those, the search handles the tactics.
                if (!b.inCheck(b.whiteToMove) && b.sq[m.to] == 0 && m.promotion == 0 && Math.abs(score) < 2000)
                    positions.add(record(b, score));
                game.play(m);
            }
            String text = game.result();
            if (text != null && text.startsWith("Checkmate")) result = text.endsWith("White wins") ? 1 : -1;
            for (byte[] p : positions) {
                out.write(p);
                out.writeByte(result);
            }
        }
        out.close();
    }

    private static byte[] record(Board b, int score) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bytes);
        d.writeByte(Long.bitCount(b.white | b.black));
        for (int s = 0; s < 64; s++) {
            int p = b.sq[s];
            if (p != 0) d.writeShort(((p > 0 ? 0 : 6) + Math.abs(p) - 1) * 64 + s);
        }
        d.writeByte(b.whiteToMove ? 1 : 0);
        d.writeShort(score);
        return bytes.toByteArray();
    }
}
