"""Train Javarda's network. Usage: python3 train.py out.bin hidden blend data1.bin [data2.bin ...]
Set INIT=old.bin to continue from an existing network (hidden may be larger than the old one)."""
import os, struct, sys
import numpy as np
from scipy import sparse

def read(paths):
    stm, other, score, result = [], [], [], []
    for path in paths:
        data = open(path, 'rb').read()
        i = 0
        while i < len(data):
            n = data[i]
            end = i + 1 + 2 * n + 4
            if end > len(data):
                break                      # the writer was stopped mid-record
            codes = np.frombuffer(data, '>i2', n, i + 1).astype(np.int32)
            white, s, r = struct.unpack_from('>bhb', data, i + 1 + 2 * n)
            kind, sq = codes // 64, codes % 64
            as_white = codes
            as_black = ((kind + 6) % 12) * 64 + (sq ^ 56)
            sign = 1 if white else -1
            stm.append(as_white if white else as_black)
            other.append(as_black if white else as_white)
            score.append(sign * s)
            result.append(sign * r)
            i = end
    return stm, other, np.array(score, np.float32), np.array(result, np.float32)

def matrix(rows, mirror):
    lengths = np.array([len(r) for r in rows])
    cols = np.concatenate(rows)
    if mirror:
        cols = cols // 64 * 64 + ((cols % 64) ^ 7)
    ptr = np.concatenate([[0], np.cumsum(lengths)])
    return sparse.csr_matrix((np.ones(len(cols), np.float32), cols, ptr), shape=(len(rows), 768))

out, hidden, blend = sys.argv[1], int(sys.argv[2]), float(sys.argv[3])
# Validation is the last 5% of every data file: DataGen writes game after game, so whole games are held out and
# no held-out position has a sibling from the same game in the training set (bar the one game on the boundary).
stm, other, scores, results, held_index, train_index = [], [], [], [], [], []
for path in sys.argv[4:]:
    a, b, score, result = read([path])
    start, cut = len(stm), len(a) - len(a) // 20
    train_index.append(np.arange(start, start + cut))
    held_index.append(np.arange(start + cut, start + len(a)))
    stm += a; other += b; scores.append(score); results.append(result)
score, result = np.concatenate(scores), np.concatenate(results)
target = 0.7 / (1 + np.exp(-score / 400)) + 0.3 * (result + 1) / 2
rng = np.random.default_rng(1)
held_index, train_index = np.concatenate(held_index), np.concatenate(train_index)
X = [sparse.vstack([matrix(rows, False), matrix(rows, True)]).tocsr() for rows in (stm, other)]
target = np.concatenate([target, target]).astype(np.float32)
train = np.concatenate([train_index, train_index + len(stm)])
test = np.concatenate([held_index, held_index + len(stm)])
print('positions', len(stm), 'held out', len(held_index), flush=True)

W = rng.normal(0, 0.05, (768, hidden)).astype(np.float32)
b = np.full(hidden, 0.1, np.float32)
v = rng.normal(0, 0.05, 2 * hidden).astype(np.float32)
c = np.zeros(1, np.float32)
base_lr = 0.006
if os.environ.get('INIT'):
    raw = open(os.environ['INIT'], 'rb').read()
    old, _ = struct.unpack_from('>if', raw, 0)
    a = np.frombuffer(raw, '>i2', 768 * old + 3 * old, 8).astype(np.float32)
    W[:, :old] = a[:768 * old].reshape(768, old) / 255
    b[:old] = a[768 * old:769 * old] / 255
    v[:] = 0
    v[:old] = a[769 * old:770 * old] / 64
    v[hidden:hidden + old] = a[770 * old:771 * old] / 64
    c[0] = struct.unpack_from('>i', raw, 8 + 2 * len(a))[0] / (255 * 64)
    base_lr = 0.0015
params = [W, b, v, c]
m1 = [np.zeros_like(p) for p in params]
m2 = [np.zeros_like(p) for p in params]

def forward(idx):
    xs = [x[idx] for x in X]
    acc = [x @ W + b for x in xs]
    hid = np.concatenate([np.clip(a, 0, 1) for a in acc], axis=1)
    pred = 1 / (1 + np.exp(-(hid @ v + c[0])))
    return xs, acc, hid, pred

step, epochs, batch = 0, int(os.environ.get('EPOCHS', 24)), 8192
decay = float(os.environ.get('WD', 0))              # decoupled weight decay on the weights
best = (float('inf'), None)                         # keep the epoch with the lowest held-out error
for epoch in range(epochs):
    lr = base_lr * (0.85 ** epoch) + 0.0001
    rng.shuffle(train)
    for start in range(0, len(train) - batch + 1, batch):
        idx = train[start:start + batch]
        xs, acc, hid, pred = forward(idx)
        dout = 2 * (pred - target[idx]) * pred * (1 - pred) / batch
        dhid = np.outer(dout, v)
        dacc = [dhid[:, k * hidden:(k + 1) * hidden] * ((acc[k] > 0) & (acc[k] < 1)) for k in range(2)]
        grads = [xs[0].T @ dacc[0] + xs[1].T @ dacc[1], dacc[0].sum(0) + dacc[1].sum(0),
                 hid.T @ dout, np.array([dout.sum()], np.float32)]
        step += 1
        for p, g, a, s in zip(params, grads, m1, m2):
            a += 0.1 * (g - a)
            s += 0.001 * (g * g - s)
            p -= lr * (a / (1 - 0.9 ** step)) / (np.sqrt(s / (1 - 0.999 ** step)) + 1e-8)
        if decay:
            W *= 1 - lr * decay
            v *= 1 - lr * decay
        np.clip(W, -1.98, 1.98, out=W)
        np.clip(v, -1.98, 1.98, out=v)
    error = float(np.mean((forward(test)[3] - target[test]) ** 2))
    print('epoch', epoch, 'held-out error', error, flush=True)
    if error < best[0]:
        best = (error, [p.copy() for p in params])
if os.environ.get('KEEP') == 'best':        # by default the last epoch is saved; only matches decide
    W, b, v, c = best[1]
    print('kept held-out error', best[0])

q = lambda a, k: np.clip(np.round(a * k), -32768, 32767).astype('>i2').tobytes()
with open(out, 'wb') as f:
    f.write(struct.pack('>if', hidden, blend))
    f.write(q(W, 255) + q(b, 255) + q(v, 64))
    f.write(struct.pack('>i', int(round(float(c[0]) * 255 * 64))))
