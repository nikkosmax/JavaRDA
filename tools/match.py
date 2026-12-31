#!/usr/bin/env python3
"""Paired engine matches with SPRT. Needs python-chess.

    python3 tools/match.py --a "java -jar new.jar" --b "java -jar old.jar" --games 800 --tc 4+0.04 --name test

--aopt/--bopt NAME=VALUE set UCI options. Each opening is played twice with colours swapped. The run stops
early when the SPRT (H0: elo <= elo0, H1: elo >= elo1, alpha = beta = 0.05) reaches a decision.
"""
import argparse, json, math, os, queue, shlex, threading, time
import chess, chess.engine, chess.pgn

p = argparse.ArgumentParser()
p.add_argument('--a', required=True); p.add_argument('--b', required=True)
p.add_argument('--aopt', action='append', default=[]); p.add_argument('--bopt', action='append', default=[])
p.add_argument('--games', type=int, default=400); p.add_argument('--tc', default='4+0.04')
p.add_argument('--name', default='match'); p.add_argument('--out', default='results')
p.add_argument('--concurrency', type=int, default=2)
p.add_argument('--elo0', type=float, default=0); p.add_argument('--elo1', type=float, default=10)
p.add_argument('--no-sprt', action='store_true')
p.add_argument('--offset', type=int, default=0, help='first opening to use')
p.add_argument('--nodes', type=int, help='fixed nodes per move instead of a clock (immune to machine load)')
args = p.parse_args()
base, inc = map(float, args.tc.split('+'))
os.makedirs(args.out, exist_ok=True)
path = os.path.join(args.out, args.name)
openings = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'openings.txt')).read().split('\n')
jobs = queue.Queue()
for i in range(args.games // 2):
    for white in (True, False): jobs.put((openings[(args.offset + i) % len(openings)], white))
lock, done = threading.Lock(), threading.Event()
wdl, bad = [0, 0, 0], []
info = {k: [0, 0, 0.0, 0] for k in 'ab'}                  # depth, nodes, seconds, moves

def start(cmd, options):
    e = chess.engine.SimpleEngine.popen_uci(shlex.split(cmd), timeout=60)
    o = dict(x.split('=', 1) for x in options)
    if 'OwnBook' in e.options: o.setdefault('OwnBook', False)
    e.configure(o)
    return e

def elo(q):
    q = min(max(q, 1e-3), 1 - 1e-3)
    return -400 * math.log10(1 / q - 1)

def report():
    w, d, l = wdl; n = w + d + l
    if not n: return ''
    score = (w + d / 2) / n
    var = (w * (1 - score) ** 2 + d * (0.5 - score) ** 2 + l * score ** 2) / n
    margin = 1.96 * math.sqrt(var / n)
    s0, s1 = (1 / (1 + 10 ** (-x / 400)) for x in (args.elo0, args.elo1))
    llr = n * (s1 - s0) * (2 * score - s0 - s1) / (2 * var) if var > 0 else 0.0
    bound = math.log(0.95 / 0.05)
    verdict = 'H1 accepted' if llr >= bound else 'H0 accepted' if llr <= -bound else 'undecided'
    if verdict != 'undecided' and not args.no_sprt and n >= 40: done.set()
    eng = {k: {'depth': round(v[0] / v[3], 1), 'nps': int(v[1] / v[2]) if v[2] else 0} for k, v in info.items() if v[3]}
    return (f'{args.name}: games={n} W{w} D{d} L{l} score={score:.3f} elo={elo(score):+.0f} '
            f'[{elo(score - margin):+.0f},{elo(score + margin):+.0f}] llr={llr:.2f} {verdict} tc={"nodes " + str(args.nodes) if args.nodes else args.tc} {json.dumps(eng)} failures={len(bad)} {bad[:2]}')

def worker():
    a, b = start(args.a, args.aopt), start(args.b, args.bopt)
    while not done.is_set():
        try: fen, a_white = jobs.get_nowait()
        except queue.Empty: break
        board = chess.Board(fen); clock = {True: base, False: base}; game = object(); score = None
        # Draws count only once they have happened: claim_draw would also end games where a
        # repetition is merely available to the side to move.
        while not (board.is_game_over() or board.is_repetition(3) or board.is_fifty_moves()) and board.ply() < 500:
            key = 'a' if board.turn == a_white else 'b'
            begun = time.time()
            try:
                limit = chess.engine.Limit(nodes=args.nodes) if args.nodes else chess.engine.Limit(
                        white_clock=clock[True], black_clock=clock[False], white_inc=inc, black_inc=inc)
                r = (a if key == 'a' else b).play(board, limit, game=game, info=chess.engine.INFO_BASIC)
                if r.move not in board.legal_moves: raise chess.engine.EngineError('illegal move %s' % r.move)
            except chess.engine.EngineError as x:
                bad.append((key, str(x), board.fen())); score = 0.0 if key == 'a' else 1.0; break
            clock[board.turn] -= time.time() - begun
            if 'depth' in r.info:
                s = info[key]; s[0] += r.info['depth']; s[1] += r.info.get('nodes', 0); s[2] += r.info.get('time', 0); s[3] += 1
            if not args.nodes and clock[board.turn] < -0.1:
                bad.append((key, 'time', board.fen())); score = 0.0 if key == 'a' else 1.0; break
            clock[board.turn] += inc
            board.push(r.move)
        if score is None:
            o = board.outcome()
            score = 0.5 if o is None or o.winner is None else float(o.winner == a_white)
        with lock:
            wdl[0 if score == 1 else 1 if score == 0.5 else 2] += 1
            g = chess.pgn.Game.from_board(board)
            white_score = score if a_white else 1 - score
            g.headers.update(White='A' if a_white else 'B', Black='B' if a_white else 'A',
                             Result={1.0: '1-0', 0.0: '0-1', 0.5: '1/2-1/2'}[white_score])
            print(g, end='\n\n', file=open(path + '.pgn', 'a'))
            open(path + '.txt', 'w').write(report() + '\n')
    a.quit(); b.quit()

threads = [threading.Thread(target=worker) for _ in range(args.concurrency)]
for t in threads: t.start()
for t in threads: t.join()
print(report())
