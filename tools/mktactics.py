#!/usr/bin/env python3
"""Builds tactics.epd from PGN games: positions where Stockfish finds exactly one clearly winning move.
Stockfish only labels this test set; nothing from it goes into the engine or its training data.
Usage: mktactics.py out.epd count game.pgn..."""
import random, sys, chess, chess.engine, chess.pgn
out, count = sys.argv[1], int(sys.argv[2])
positions = []
for path in sys.argv[3:]:
    f = open(path)
    while (g := chess.pgn.read_game(f)):
        b = g.board()
        for i, m in enumerate(g.mainline_moves()):
            if 12 < i and i % 3 == 0: positions.append((b.fen(), b.peek().to_square if b.move_stack else -1))
            b.push(m)
random.seed(6); random.shuffle(positions)
sf = chess.engine.SimpleEngine.popen_uci('/usr/games/stockfish'); found = []; seen = set()
for fen, last in positions:
    if len(found) >= count: break
    b = chess.Board(fen)
    if b.board_fen() in seen or b.legal_moves.count() < 5: continue
    seen.add(b.board_fen())
    quick = sf.analyse(b, chess.engine.Limit(depth=10), multipv=2)
    s = [x['score'].relative.score(mate_score=10000) for x in quick]
    if not (s[0] - s[1] >= 150 and s[0] >= 80) or quick[0]['pv'][0].to_square == last: continue
    deep = sf.analyse(b, chess.engine.Limit(depth=17), multipv=2)
    s = [x['score'].relative.score(mate_score=10000) for x in deep]
    if s[0] - s[1] >= 150 and s[0] >= 80:
        found.append(f"{fen}; bm {deep[0]['pv'][0].uci()}")
sf.quit(); open(out, 'w').write('\n'.join(found) + '\n'); print(len(found))
