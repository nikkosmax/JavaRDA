# JavaRDA 0.7.6

**Java Recursive Depth Analyzer**, a chess engine and Android app.

## AI authorship

The code, training scripts and documentation in this repository were written by AI (Anthropic's Claude), directed by
the project owner. The network was trained only on the engine's own self-play games.

## License

GPL-3.0 (see LICENSE). Piece images: Colin M.L. Burnett, GPLv2+. Opening tables: lichess-org/chess-openings, CC0.

A small, independent chess engine in Java. No external chess code.

## Build and run (JDK 9 or newer)

    javac --release 8 -d out/classes src/javarda/*.java   # book needs openings/ on the classpath
    java -cp "out/classes:." javarda.Uci              # use ; instead of : on Windows

On Linux or macOS `./build.sh` also produces `out/javarda.jar`; run it with `java -jar out/javarda.jar`.
In a chess GUI (Cute Chess, Arena, BanksiaGUI) add an engine with command `java -jar /path/to/javarda.jar`.

Move generator check: type `position startpos` then `go perft 4` (expect 197281).

## Android app

Needs `aapt`, `zipalign`, `apksigner`, `dalvik-exchange` and an `android.jar`
(Ubuntu packages `aapt zipalign apksigner dalvik-exchange android-sdk-platform-23`), then:

    ./build.sh apk

The signing key is not part of the source. Set `JAVARDA_KEYSTORE` to your keystore (password `android`, or set
`JAVARDA_KEYSTORE_PASS`); without it one is created at `~/.javarda/debug.keystore`. An APK signed with another key
cannot be installed over an earlier version.

## Layout

    src/javarda/Board.java      position, move generation, rules
    src/javarda/Move.java       move and UCI notation
    src/javarda/Game.java       history, game results
    src/javarda/Evaluator.java  hand-written evaluation, blended with the network
    src/javarda/Network.java    small efficiently updatable network
    src/javarda/Attacks.java    bitboard attack tables
    net/nn.bin                  trained weights
    tools/                      data generator, trainer (numpy, scipy) and match runner, tests
    src/javarda/Search.java     multithreaded alpha-beta search (Lazy SMP)
    src/javarda/Table.java      shared transposition table and move history
    src/javarda/Book.java       opening book and names
    openings/                   lichess-org/chess-openings tables (CC0)
    src/javarda/Uci.java        UCI entry point
    android/                    touch board for Android

## Options

`Threads` (default 1; use at most the number of physical cores), `Hash` in MB (default 64, at most 8192; large sizes need a matching `-Xmx`), `OwnBook`, `Ponder`,
`Move Overhead`, `Clear Hash`. `go` accepts clocks, `depth`, `nodes`, `movetime`, `mate`, `searchmoves`,
`infinite`, `ponder` and `perft`. `bench [depth]` searches fixed positions and reports nodes, speed and the share
of beta cut-offs made by the first move.

## Testing

    tools/build.sh /tmp/new.jar                        # engine jar for testing
    mkdir -p out/test && javac -d out/test src/javarda/*.java tools/Tests.java && cp openings/*.tsv net/nn.bin out/test/
    java -cp out/test javarda.Tests                    # rules, search, invalid input, threads
    python3 tools/uci_test.py "java -jar /tmp/new.jar"  # protocol robustness
    python3 tools/tactics.py "java -jar /tmp/new.jar" 500
    python3 tools/match.py --a "java -jar /tmp/new.jar" --b "java -jar old.jar" --tc 10+0.1 --games 400
    python3 tools/bench_threads.py "java -jar /tmp/new.jar"
    tools/nets.sh /tmp/new.jar net/nn.bin candidate.bin  # network against network, fixed nodes, SPRT
    tools/tune.sh /tmp/new.jar rfp=110 asp=12            # search constants, fixed nodes, SPRT

The Python tools need `python-chess` (`train.py` needs numpy and scipy). Rules: change one thing, test it,
keep it only if it wins.

## Training the network

    javac -d out/gen src/javarda/*.java tools/DataGen.java
    java -cp out/gen javarda.DataGen data1.bin 60 101 net/nn.bin   # minutes, seed, labelling network
    INIT=net/nn.bin python3 tools/train.py new.bin 128 0.5 data*.bin

The current network was trained on about 31 million self-play positions at 6000 nodes a move (0.6 used 2.4 million). The data is not
shipped. Held-out error did not predict playing strength here, so judge networks by matches.

## Layout

    src/javarda/    Board, Move, Game, Attacks (rules); Search, Table; Evaluator, Network; Book; Uci
    net/            nn.bin (current), nn-0.6.bin (previous, for comparison)
    tools/          tests, matches, tactics, data generator, trainer
    openings/       lichess-org/chess-openings tables (CC0)
    android/        touch board for Android

## Unfinished

See CHANGELOG.md for what was measured. Hand-written evaluation weights are untuned, more than 2 threads has
never been strength-tested, tablebase support is new (Syzygy .rtbw only, up to 5 pieces, set SyzygyPath; no .rtbz) and not strength-tested, and the app has not been run on a phone by the author.

## Credits

Pieces: Colin M.L. Burnett, GPLv2+ (see android/assets/pieces/CREDITS.txt). Openings: lichess-org/chess-openings, CC0.
