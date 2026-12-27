package javarda.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.RectF;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import javarda.Board;
import javarda.Book;
import javarda.Game;
import javarda.Move;
import javarda.Search;
import javarda.Table;

public final class MainActivity extends Activity {
    private final Handler ui = new Handler();
    private Game game = new Game();
    private Search search = new Search();
    private Table table;                 // kept for the whole game
    // Leave one core for the interface; more than four adds heat faster than strength on a phone.
    private final int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
    private boolean humanWhite = true, thinking, paused;
    private int selected = -1;
    private volatile int generation;
    private Move last;
    private TextView status;
    private BoardView view;
    private EvalBar bar;
    private Book book;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.rgb(32, 32, 32));
        status = new TextView(this);
        status.setTextSize(20);
        status.setTextColor(Color.WHITE);
        status.setGravity(Gravity.CENTER);
        status.setPadding(16, 16, 16, 16);
        root.addView(status);
        bar = new EvalBar(this);
        root.addView(bar, new LinearLayout.LayoutParams(-1, (int) (30 * getResources().getDisplayMetrics().density)));
        view = new BoardView(this);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(button("Play White", true));
        buttons.addView(button("Play Black", false));
        Button undo = new Button(this);
        undo.setText("Undo");
        undo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { undo(); }
        });
        buttons.addView(undo);
        root.addView(buttons);
        setContentView(root);
        try {
            javarda.Network.load(getAssets().open("nn.bin"));     // before any Board is created
        } catch (IOException e) {
            android.util.Log.w("JavaRDA", "No network, using the hand-written evaluation", e);
        }
        new Thread(new Runnable() {
            @Override public void run() { book(); }          // load ahead of the first move
        }).start();
        if (!restore()) newGame(true);
    }

    /** The game survives the app being closed: its moves are written down and replayed on the next start. */
    private void save() {
        StringBuilder moves = new StringBuilder();
        for (Move m : game.moves()) moves.append(m).append(' ');
        getPreferences(MODE_PRIVATE).edit().putString("moves", moves.toString().trim())
                .putBoolean("humanWhite", humanWhite).apply();
    }

    private boolean restore() {
        String moves = getPreferences(MODE_PRIVATE).getString("moves", null);
        if (moves == null) return false;
        Game saved = new Game();
        for (String m : moves.split(" ")) if (!m.isEmpty() && !saved.play(m)) return false;
        game = saved;
        table = new Table(32);
        humanWhite = getPreferences(MODE_PRIVATE).getBoolean("humanWhite", true);
        last = game.lastMove();
        next();
        return true;
    }

    @Override protected void onResume() {
        super.onResume();
        if (paused) {                 // analysis was stopped in onPause; start it again
            paused = false;
            if (!thinking) next();
        }
    }

    private synchronized Book book() {
        if (book == null) {
            Book loading = new Book();
            try {
                for (char c = 'a'; c <= 'e'; c++)
                    loading.load(new InputStreamReader(getAssets().open("openings/" + c + ".tsv"), "UTF-8"));
            } catch (IOException e) {
                android.util.Log.e("JavaRDA", "Could not load the opening book", e);
            }
            book = loading;
        }
        return book;
    }

    private Button button(String label, final boolean white) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { newGame(white); }
        });
        return b;
    }

    private void newGame(boolean white) {
        search.stop();
        generation++;
        game = new Game();
        table = new Table(32);          // fresh: an old search may still be winding down with the old one
        humanWhite = white;
        thinking = false;
        selected = -1;
        last = null;
        view.cancelAnimation();
        bar.set(0, "0.0");
        next();
    }

    /** Takes back your last move and any reply, so it is your turn again. Works while JavaRDA thinks. */
    private void undo() {
        boolean myTurn = game.board().whiteToMove == humanWhite;
        // Playing Black, JavaRDA's first move alone is not something you can take back.
        int count = myTurn ? 2 : 1;
        if (!humanWhite && game.history().size() < 2) return;
        if (game.history().size() < count) return;
        search.stop();
        view.cancelAnimation();
        for (int i = 0; i < count; i++) game.undo();
        last = game.lastMove();
        selected = -1;
        thinking = false;
        next();
    }

    /** Updates the status line, then lets the engine move or analyse. */
    private void next() {
        view.invalidate();
        search.stop();
        final int id = ++generation;
        final String result = game.result();
        final Board board = game.board();
        if (result != null) {
            status.setText(result);
            if (result.startsWith("Draw")) bar.set(0, "\u00BD-\u00BD");
            else if (board.whiteToMove) bar.set(-Search.MATE, "0-1");
            else bar.set(Search.MATE, "1-0");
            return;
        }
        final boolean engineTurn = board.whiteToMove != humanWhite;
        thinking = engineTurn;
        final String prompt = engineTurn ? "JavaRDA is thinking..."
                : board.inCheck(humanWhite) ? "Check. Your move" : "Your move";
        status.setText(prompt);
        search = new Search(table, threads);
        final Search s = search;
        final List<Long> history = game.history();
        new Thread(new Runnable() {
            @Override public void run() {
                Book b = book();
                final String name = b.name(board);
                if (name != null) ui.post(new Runnable() {
                    @Override public void run() {
                        if (id == generation) status.setText(prompt + "\n" + name);
                    }
                });
                Move m = engineTurn ? b.pick(board, new Random()) : null;
                if (m != null) {                                   // book move: brief pause so it is visible
                    try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                }
                if (id != generation) return;
                if (m == null) {
                    m = s.bestMove(board, history, 64, engineTurn ? 2500 : 4000, new Search.Listener() {
                        @Override public void onDepth(int d, int score, long nodes, long ms, Move best) {
                            showScore(id, board.whiteToMove ? score : -score);
                        }
                    });
                }
                final Move chosen = m;
                if (engineTurn) ui.post(new Runnable() {
                    @Override public void run() {
                        if (id != generation) return;
                        thinking = false;
                        move(chosen);
                    }
                });
            }
        }).start();
    }

    /** score is from White's point of view. */
    private void showScore(final int id, final int score) {
        final String text;
        if (Math.abs(score) > Search.MATE - 100) {
            text = (score > 0 ? "+M" : "-M") + (Search.MATE - Math.abs(score) + 1) / 2;
        } else {
            text = String.format(java.util.Locale.US, "%+.1f", score / 100.0);
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (id == generation) bar.set(score, text);
            }
        });
    }

    private void move(Move m) {
        view.animate(game.board(), m);
        game.play(m);
        last = m;
        selected = -1;
        next();
    }

    private void tap(int square) {
        Board b = game.board();
        if (thinking || game.result() != null || b.whiteToMove != humanWhite) return;
        final List<Move> matches = new ArrayList<Move>();
        for (Move m : b.legalMoves()) if (m.from == selected && m.to == square) matches.add(m);
        if (matches.isEmpty()) {
            selected = b.sq[square] * (humanWhite ? 1 : -1) > 0 ? square : -1;
            view.invalidate();
        } else if (matches.size() == 1) {
            move(matches.get(0));
        } else {
            final int id = generation;
            final Board before = b;
            new AlertDialog.Builder(this)
                .setTitle("Promote to")
                .setItems(new String[] {"Queen", "Rook", "Bishop", "Knight"}, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (id == generation && game.board() == before) move(matches.get(which));
                    }
                })
                .show();
        }
    }

    @Override protected void onPause() {
        // Do not keep several cores busy while the app is in the background.
        if (!thinking) search.stop();
        paused = true;
        save();
        super.onPause();
    }

    @Override protected void onDestroy() {
        search.stop();
        generation++;
        super.onDestroy();
    }

    private final class BoardView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Bitmap[] images = new Bitmap[13];
        private final RectF target = new RectF();
        private float size, left, top;
        private static final long SLIDE_MS = 220;
        private Move moving;              // move being animated, or null
        private int captured, victimSquare, rookFrom = -1, rookTo = -1;
        private long started;

        void cancelAnimation() { moving = null; rookFrom = rookTo = -1; }

        /** Call with the position before the move is played. */
        void animate(Board before, Move m) {
            moving = m;
            started = android.os.SystemClock.uptimeMillis();
            int type = Math.abs(before.sq[m.from]);
            victimSquare = type == Board.PAWN && m.to == before.epSquare ? m.to + (before.sq[m.from] > 0 ? -8 : 8) : m.to;
            captured = before.sq[victimSquare];
            rookFrom = rookTo = -1;
            if (type == Board.KING && Math.abs(m.to - m.from) == 2) {
                rookFrom = m.to > m.from ? m.from + 3 : m.from - 4;
                rookTo = (m.from + m.to) / 2;
            }
        }

        private float squareX(int i) { return left + (humanWhite ? i % 8 : 7 - i % 8) * size; }
        private float squareY(int i) { return top + (humanWhite ? 7 - i / 8 : i / 8) * size; }

        private void piece(Canvas canvas, int piece, float x, float y, int alpha) {
            target.set(x, y, x + size, y + size);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(alpha, 0, 0, 0));
            canvas.drawBitmap(images[piece + 6], null, target, paint);
        }

        BoardView(Context c) {
            super(c);
            paint.setFilterBitmap(true);
            for (int type = 1; type <= 6; type++) {
                char letter = "PNBRQK".charAt(type - 1);
                images[6 + type] = image("w" + letter);
                images[6 - type] = image("b" + letter);
            }
        }

        private Bitmap image(String name) {
            try {
                return BitmapFactory.decodeStream(getAssets().open("pieces/" + name + ".png"));
            } catch (IOException e) {
                throw new IllegalStateException("Missing piece image " + name, e);
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            size = Math.min(getWidth(), getHeight()) / 8f;
            left = (getWidth() - 8 * size) / 2;
            top = (getHeight() - 8 * size) / 2;
            Board b = game.board();
            List<Move> legal = selected >= 0 ? b.legalMoves() : new ArrayList<Move>();
            float progress = 1;
            if (moving != null) {
                progress = Math.min(1f, (android.os.SystemClock.uptimeMillis() - started) / (float) SLIDE_MS);
                if (progress >= 1) cancelAnimation();
            }
            int turnKing = b.whiteToMove ? Board.KING : -Board.KING;
            boolean check = b.inCheck(b.whiteToMove);
            for (int i = 0; i < 64; i++) {
                float x = squareX(i), y = squareY(i);
                boolean light = (i % 8 + i / 8) % 2 == 1;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(light ? Color.rgb(238, 216, 180) : Color.rgb(166, 122, 91));
                if (last != null && (i == last.from || i == last.to)) paint.setColor(Color.rgb(205, 210, 106));
                if (i == selected) paint.setColor(Color.rgb(106, 160, 90));
                canvas.drawRect(x, y, x + size, y + size, paint);
                if (check && b.sq[i] == turnKing) {                      // pulsing check warning
                    double wave = Math.sin(android.os.SystemClock.uptimeMillis() / 200.0);
                    paint.setColor(Color.argb((int) (150 + 60 * wave), 220, 40, 30));
                    canvas.drawCircle(x + size / 2, y + size / 2, size / 2, paint);
                }
            }
            for (int i = 0; i < 64; i++) {
                boolean sliding = moving != null && (i == moving.to || i == rookTo);
                if (b.sq[i] != 0 && !sliding) piece(canvas, b.sq[i], squareX(i), squareY(i), 255);
                for (Move m : legal) {
                    if (m.from == selected && m.to == i) {
                        float x = squareX(i) + size / 2, y = squareY(i) + size / 2;
                        paint.setColor(Color.argb(130, 30, 90, 30));
                        if (b.sq[i] == 0) {
                            paint.setStyle(Paint.Style.FILL);
                            canvas.drawCircle(x, y, size * 0.16f, paint);
                        } else {
                            paint.setStyle(Paint.Style.STROKE);
                            paint.setStrokeWidth(size * 0.08f);
                            canvas.drawCircle(x, y, size * 0.45f, paint);
                        }
                        break;
                    }
                }
            }
            if (moving != null) {
                float t = progress * progress * (3 - 2 * progress);      // ease in and out
                if (captured != 0) piece(canvas, captured, squareX(victimSquare), squareY(victimSquare), (int) (255 * (1 - t)));
                if (rookFrom >= 0) slide(canvas, b.sq[rookTo], rookFrom, rookTo, t);
                slide(canvas, b.sq[moving.to], moving.from, moving.to, t);
            }
            if (moving != null || check) postInvalidateDelayed(16);
        }

        private void slide(Canvas canvas, int what, int from, int to, float t) {
            piece(canvas, what, squareX(from) + (squareX(to) - squareX(from)) * t,
                    squareY(from) + (squareY(to) - squareY(from)) * t, 255);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() != MotionEvent.ACTION_DOWN) return true;
            int col = (int) Math.floor((e.getX() - left) / size), row = (int) Math.floor((e.getY() - top) / size);
            if (col < 0 || col > 7 || row < 0 || row > 7) return true;
            tap(humanWhite ? (7 - row) * 8 + col : row * 8 + 7 - col);
            return true;
        }
    }

    private static final class EvalBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float share = 0.5f;          // White's part of the bar
        private float shown = 0.5f;          // eases towards share
        private String text = "0.0";

        EvalBar(Context c) { super(c); }

        void set(int score, String label) {
            share = (float) (1 / (1 + Math.exp(-score / 250.0)));
            text = label;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            paint.setColor(Color.rgb(75, 75, 75));
            canvas.drawRect(0, 0, w, h, paint);
            paint.setColor(Color.rgb(240, 240, 240));
            canvas.drawRect(0, 0, w * shown, h, paint);
            boolean whiteBetter = share >= 0.5f;
            paint.setColor(whiteBetter ? Color.BLACK : Color.WHITE);
            paint.setTextSize(h * 0.62f);
            paint.setTextAlign(whiteBetter ? Paint.Align.LEFT : Paint.Align.RIGHT);
            canvas.drawText(text, whiteBetter ? h / 3 : w - h / 3, h / 2 - (paint.ascent() + paint.descent()) / 2, paint);
            if (Math.abs(share - shown) > 0.002f) {
                shown += (share - shown) * 0.2f;
                postInvalidateDelayed(16);
            }
        }
    }
}
