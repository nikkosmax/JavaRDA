#!/usr/bin/env python3
"""Usage: tactics.py "engine command" [millis] [suite]. Counts positions solved."""
import os, shlex, sys, chess, chess.engine
ms = int(sys.argv[2]) if len(sys.argv) > 2 else 500
suite = sys.argv[3] if len(sys.argv) > 3 else os.path.join(os.path.dirname(os.path.abspath(__file__)), 'tactics.epd')
e = chess.engine.SimpleEngine.popen_uci(shlex.split(sys.argv[1]), timeout=60)
if 'OwnBook' in e.options: e.configure({'OwnBook': False})
solved = total = 0
for line in open(suite):
    if not line.strip(): continue
    fen, best = line.strip().split('; bm ')
    r = e.play(chess.Board(fen), chess.engine.Limit(time=ms / 1000), game=object())
    solved += r.move.uci() == best; total += 1
e.quit(); print(f'solved {solved}/{total} at {ms} ms')
