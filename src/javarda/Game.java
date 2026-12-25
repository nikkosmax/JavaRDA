package javarda;

import java.util.ArrayList;
import java.util.List;

/** Current position plus the history needed for draw rules. */
public final class Game {
    private Board board;
    private final List<Long> history = new ArrayList<Long>();   // keys of earlier positions

    private final List<Board> earlier = new ArrayList<Board>();
    private final List<Move> played = new ArrayList<Move>();

    public Game() { this(Board.fromFen(Board.START)); }
    public Game(Board start) { board = start; }

    public Board board() { return board; }
    public List<Long> history() { return new ArrayList<Long>(history); }

    public void play(Move m) {
        history.add(board.key());
        earlier.add(board);
        played.add(m);
        board = board.apply(m);
    }

    /** Takes back one move. Returns false at the start of the game. */
    public boolean undo() {
        if (earlier.isEmpty()) return false;
        int last = earlier.size() - 1;
        board = earlier.remove(last);
        history.remove(last);
        played.remove(last);
        return true;
    }

    /** All moves played, oldest first. */
    public List<Move> moves() { return new ArrayList<Move>(played); }

    /** The move that led to this position, or null. */
    public Move lastMove() { return played.isEmpty() ? null : played.get(played.size() - 1); }

    /** Plays a move given in UCI notation. Returns false if it is not legal. */
    public boolean play(String uci) {
        for (Move m : board.legalMoves()) {
            if (m.toString().equals(uci)) { play(m); return true; }
        }
        return false;
    }

    /** Null while the game is still running. */
    public String result() {
        if (board.legalMoves().isEmpty()) {
            if (!board.inCheck(board.whiteToMove)) return "Draw by stalemate";
            return board.whiteToMove ? "Checkmate. Black wins" : "Checkmate. White wins";
        }
        if (board.halfmoveClock >= 100) return "Draw by the 50-move rule";
        if (board.insufficientMaterial()) return "Draw: insufficient material";
        long key = board.key();
        int seen = 1;
        for (long k : history) if (k == key) seen++;
        return seen >= 3 ? "Draw by repetition" : null;
    }
}
