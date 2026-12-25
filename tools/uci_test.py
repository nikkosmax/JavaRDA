#!/usr/bin/env python3
"""Protocol robustness. Usage: uci_test.py "engine command"."""
import shlex, subprocess, sys, time, threading, queue
p = subprocess.Popen(shlex.split(sys.argv[1]), stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
out = queue.Queue()
threading.Thread(target=lambda: [out.put(l.strip()) for l in p.stdout], daemon=True).start()
failed = 0
def send(x): p.stdin.write(x + '\n'); p.stdin.flush()
def expect(prefix, seconds=10):
    end = time.time() + seconds; seen = []
    while time.time() < end:
        try: line = out.get(timeout=0.1)
        except queue.Empty: continue
        seen.append(line)
        if line.startswith(prefix): return line, seen
    return None, seen
def check(ok, what):
    global failed
    print('ok  ' if ok else 'FAIL', what); failed += not ok
def silent(seconds): return expect('bestmove', seconds)[0] is None
def ready(what):
    send('isready'); check(expect('readyok')[0] is not None, 'alive after ' + what)
send('uci'); check(expect('uciok')[0], 'uci')
send('setoption name OwnBook value false'); ready('start')
for bad in ['position fen garbage', 'position fen 8/8/8/8/8/8/8/8 w - - 0 1', 'position startpos moves e2e5',
            'position', 'go depth x', 'go movetime abc depth 1', 'setoption name Hash value lots', 'setoption', 'xyzzy', 'ponderhit', 'stop']:
    send(bad)
    if bad.startswith('go'): check(expect('bestmove')[0], 'answers ' + bad)
    ready(bad)
send('position startpos'); send('go nodes 5000'); line, seen = expect('bestmove')
info = [l for l in seen if ' nodes ' in l]
check(line and info and int(info[-1].split(' nodes ')[1].split()[0]) <= 5000, 'go nodes')
send('go depth 6 searchmoves a2a3 h2h3'); line = expect('bestmove')[0]
check(line and line.split()[1] in ('a2a3', 'h2h3'), 'go searchmoves')
send('position fen 6k1/5ppp/8/8/8/8/8/R5K1 w - - 0 1'); send('go mate 1'); line = expect('bestmove')[0]
check(line and line.split()[1] == 'a1a8', 'go mate 1')
send('position startpos'); send('go infinite'); check(silent(1.0), 'infinite stays silent'); send('stop'); check(expect('bestmove', 2)[0], 'stop')
send('go ponder wtime 2000 btime 2000'); check(silent(1.0), 'ponder stays silent'); send('ponderhit'); check(expect('bestmove', 3)[0], 'ponderhit')
send('go depth 1'); check(expect('bestmove')[0], 'depth 1')
send('go wtime -5 btime 100'); check(expect('bestmove', 2)[0], 'negative clock')
send('quit'); p.wait(5)
print('failures', failed); sys.exit(1 if failed else 0)
