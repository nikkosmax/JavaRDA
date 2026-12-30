# Unreleased

- Network and trainer support output buckets chosen by piece count (`BUCKETS=8` when training). Single-output networks
  load and play as before. No bucketed network has been trained or tested; no strength gain is claimed.

# 0.7.6

* Network widened from 128 to 256 hidden units (continued from the 0.7.5 net on the same data).
* 5+0.05, 500 games against 0.7.5: W158 D226 L116, +29 Elo [+7, +52], no failures. About 7% fewer nodes per second.

# 0.7.5

* Eight output buckets, chosen by piece count; network retrained on 20 self-play data files (about 38 million positions).
* Syzygy .rtbw probing up to 5 pieces (UCI option SyzygyPath), own reader. No .rtbz. Strength effect not measured.
* Fixed 12000 nodes: +15 Elo [-4, +33] over 837 games against the bucket net trained on 16 files;
  +20 [-7, +49] over 408 games against the 0.7.3 net. Neither interval excludes zero. No timed match for this net.

# 0.7.3

- New network, same shape, trained on about 31 million positions (0.7.2 used 16.1 million): +51 Elo [+22, +81] against
  the previous one over 363 self-play games at 12000 nodes a move (SPRT stopped there). The Stockfish figure has not
  been measured with it.
- `Hash` may now be set up to 8192 MB (was 1024). Java needs a heap to match (`java -Xmx10g -jar javarda.jar` for
  8192); if it does not fit, the size is halved until it does. Tested up to 4096 MB. No strength gain is claimed.
- `bench` no longer crashes when the hash does not fit in memory.
- Speed: the network's output sum is now a loop the JIT can vectorise. Same search tree (identical node counts),
  about 9-18% more nodes/s in `bench` on the development machine.
- Tried and not kept, each at 8+0.08 against the faster build: double extensions (margin 25), 1000 games,
  +12 [-2, +25]; negative extensions, 1000 games, 0 [-13, +13].

# 0.7.2

- Search: singular extensions from depth 8. Against 0.7.1 at 8+0.08: 333 games, 83 won, 202 drawn, 48 lost,
  +37 [+13, +60] (the run stopped on passing SPRT, so the true gain is likely somewhat smaller).
- The same from depth 7 showed no gain on the clock (-8 [-45, +30], 138 games).

# 0.7.1

- Search: the quiescence delta margin went from 200 to 300. Against 0.7: 500 games at 12000 nodes a move, +36
  [+12, +60]; 239 games at 5+0.05, +39 [+11, +69].
- Tried and not kept: correction history (-13), and other changes to null move, reductions and pruning margins
  (none clearly better).

# 0.7

- Network: 128 hidden units (was 64), trained on 16.1M self-play positions. Against the previous 128-unit
  network, 600 games at 12000 nodes a move: 256 won, 185 drawn, 159 lost, +57 [+34, +80].
- Trainer: stores positions compactly and builds inputs batch by batch. Same output as before; on 1.45M
  positions peak memory fell from 2120 MB to 293 MB.

# 0.6

Strength (each alone, 12000 nodes a move against the same build without it, Elo with 95% interval):

- Network retrained on 2.4M positions (warm start from 0.5): +56 [+25, +88].
- Continuation history and capture history together: +20 [-3, +43]. Kept, though not proven at 95%.
- Network updates are computed only when a position is evaluated: same search tree, about 10% more nodes/s
  in `bench`. No speed gain over 0.5 in real play, because the new histories cost about as much.

Whole engine against 0.5 at 10+0.1, 400 games: 106 won, 211 drawn, 83 lost, about +20 [-3, +44].

Protocol and app:

- Invalid FENs are refused and the previous position kept; bad `go`/`setoption` values are reported, not fatal.
- Added `go nodes`, `mate`, `searchmoves`, `ponder`/`ponderhit`, Ponder, Move Overhead, Clear Hash, `bench`,
  multi-move PV and `hashfull`. Threads may now be set up to 64.
- Time per move is computed from the clock after the overhead is subtracted.
- Android: the game is saved and restored; analysis resumes after a pause.
- The signing key is no longer in the source tree.
- Validation data is now held out by game. Added tools for matches (SPRT), tactics, protocol and thread tests.

Tried and rejected (no gain or weaker): singular extensions (-19), ProbCut (-32), reducing bad captures (-29),
check extensions at every depth (+1), history pruning (+1), LMR divisor 1.90/2.70, aspiration window 12/35,
reverse futility margin 70 (no gain) and 110 (+15, inside the noise), a 128-neuron network (+3, slower), network
share 0.35 (-3), 0.75 (-60) and 1.0 (about -190), a network trained from scratch (-8).
