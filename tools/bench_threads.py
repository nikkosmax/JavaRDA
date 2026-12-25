#!/usr/bin/env python3
"""Usage: bench_threads.py "engine command". Speed, time to depth, agreement and memory for 1, 2, 4, 8 threads."""
import os, shlex, sys, time, chess, chess.engine, resource
FENS = [chess.STARTING_FEN, "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1",
        "r4rk1/1pp1qppp/p1np1n2/2b1p1B1/2B1P1b1/P1NP1N2/1PP1QPPP/R4RK1 w - - 0 10",
        "r1bq1rk1/pp2bppp/2n2n2/3p4/3P4/2N2N2/PP2BPPP/R1BQ1RK1 w - - 0 10",
        "2rq1rk1/pb1nbppp/1p2pn2/8/2BP4/P1N1BN2/1P2QPPP/2RR2K1 b - - 0 13", "8/2p5/3p4/KP5r/1R3p1k/8/4P1P1/8 w - - 0 1"]
def cpu(pid):
    f = open(f'/proc/{pid}/stat').read().rsplit(')', 1)[1].split()
    return (int(f[11]) + int(f[12])) / os.sysconf('SC_CLK_TCK')
def rss(pid):
    return next(int(l.split()[1]) for l in open(f'/proc/{pid}/status') if l.startswith('VmHWM')) // 1024
reference = None
print('threads nodes/s  depth16_ms  same_move_as_1  cpu_cores  peak_MB')
for n in (1, 2, 4, 8):
    e = chess.engine.SimpleEngine.popen_uci(shlex.split(sys.argv[1]), timeout=300)
    if n > e.options['Threads'].max:
        print(f'{n:>7} not allowed by this engine'); e.quit(); continue
    e.configure({'Threads': n, 'Hash': 64, 'OwnBook': False})
    pid = e.transport.get_pid()
    for f in FENS: e.play(chess.Board(f), chess.engine.Limit(time=0.5), game=object())   # warm up the JIT
    moves, to_depth, nodes, secs, used = [], 0, 0, 0, 0
    for f in FENS:
        c, t = cpu(pid), time.time()
        r = e.play(chess.Board(f), chess.engine.Limit(depth=16), game=object(), info=chess.engine.INFO_ALL)
        dt = time.time() - t
        to_depth += dt; used += cpu(pid) - c; nodes += r.info.get('nodes', 0); secs += dt; moves.append(r.move)
    reference = reference or moves
    print(f'{n:>7} {int(nodes / secs):>8} {int(to_depth * 1000):>10} {sum(a == b for a, b in zip(moves, reference)):>10}/{len(FENS)}'
          f' {used / secs:>10.2f} {rss(pid):>8}', flush=True)
    e.quit()
