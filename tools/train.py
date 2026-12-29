"""Train JavaRDA's network. Usage: python3 train.py out.bin hidden blend data1.bin [data2.bin ...]
Set INIT=old.bin to continue from an existing network (hidden may be larger than the old one).
Set BUCKETS=8 for eight outputs chosen by piece count; a single-output INIT network is copied into all of them."""
import os, struct, sys
from array import array
import numpy as np
from scipy import sparse

def read(paths):
    """Compact arrays: a few dozen bytes per position, so tens of millions fit in memory."""
    codes, counts, stm, score, result = bytearray(), bytearray(), bytearray(), array('h'), array('b')
    for path in paths:
        data = open(path, 'rb').read()
        i = 0
        while i < len(data):
            n = data[i]
            end = i + 1 + 2 * n + 4
            if end > len(data):
                break                      # the writer was stopped mid-record
            codes += data[i + 1:i + 1 + 2 * n]
            white, s, r = struct.unpack_from('>bhb', data, i + 1 + 2 * n)
            counts.append(n)
            stm.append(white)
            score.append(s)
            result.append(r)
            i = end
    return codes, counts, stm, score, result

out, hidden, blend = sys.argv[1], int(sys.argv[2]) & 0xffff, float(sys.argv[3])     # hidden may be a header word
init = open(os.environ['INIT'], 'rb').read() if os.environ.get('INIT') else None
old_shape = struct.unpack_from('>i', init)[0] if init else 0
old, old_buckets = old_shape & 0xffff, max(1, old_shape >> 16)
buckets = int(os.environ.get('BUCKETS') or old_buckets)
assert 1 <= buckets <= 32 and old_buckets in (1, buckets), 'bucket counts do not fit'
# Validation is the last 5% of every data file: DataGen writes game after game, so whole games are held out and
# no held-out position has a sibling from the same game in the training set (bar the one game on the boundary).
codes, counts, stm = bytearray(), bytearray(), bytearray()
scores, results, held_index, train_index = array('h'), array('b'), [], []
for path in sys.argv[4:]:
    c_, n_, m_, s_, r_ = read([path])
    start, size = len(counts), len(n_)
    cut = size - size // 20
    train_index.append(np.arange(start, start + cut))
    held_index.append(np.arange(start + cut, start + size))
    codes += c_; counts += n_; stm += m_; scores += s_; results += r_
N = len(counts)
codes = np.frombuffer(codes, '>i2').astype(np.int16)
ptr = np.zeros(N + 1, np.int64)
np.cumsum(np.frombuffer(counts, np.uint8), out=ptr[1:])
white_to_move = np.frombuffer(stm, np.uint8).astype(bool)
sign = np.where(white_to_move, 1, -1).astype(np.float32)
score = sign * np.frombuffer(scores, np.int16).astype(np.float32)
result = sign * np.frombuffer(results, np.int8).astype(np.float32)
target = (0.7 / (1 + np.exp(-score / 400)) + 0.3 * (result + 1) / 2).astype(np.float32)
del counts, stm, scores, results, score, result, sign

def inputs(idx):
    """The two sparse input matrices for these rows. idx >= N means the left-right mirror image."""
    row, mirrored = idx % N, idx >= N
    lengths = ptr[row + 1] - ptr[row]
    out_ptr = np.concatenate([[0], np.cumsum(lengths)])
    flat = np.repeat(ptr[row] - out_ptr[:-1], lengths) + np.arange(out_ptr[-1])
    as_white = codes[flat].astype(np.int32)
    as_black = ((as_white // 64 + 6) % 12) * 64 + ((as_white % 64) ^ 56)
    white = np.repeat(white_to_move[row], lengths)
    flip = np.repeat(mirrored, lengths) * 7
    ones = np.ones(len(flat), np.float32)
    return [sparse.csr_matrix((ones, cols ^ flip, out_ptr), shape=(len(idx), 768))
            for cols in (np.where(white, as_white, as_black), np.where(white, as_black, as_white))]

rng = np.random.default_rng(1)
held_index, train_index = np.concatenate(held_index), np.concatenate(train_index)
train = np.concatenate([train_index, train_index + N])
test = np.concatenate([held_index, held_index + N])
print('positions', N, 'held out', len(held_index), flush=True)

W = rng.normal(0, 0.05, (768, hidden)).astype(np.float32)
b = np.full(hidden, 0.1, np.float32)
v = np.repeat(rng.normal(0, 0.05, (1, 2 * hidden)), buckets, axis=0).astype(np.float32)     # [bucket, both sides]
c = np.zeros(buckets, np.float32)
base_lr = 0.006
if init:
    n_old = 768 * old + old + 2 * old * old_buckets                 # number of 16-bit weights in the file
    a = np.frombuffer(init, '>i2', n_old, 8).astype(np.float32)
    W[:, :old] = a[:768 * old].reshape(768, old) / 255
    b[:old] = a[768 * old:769 * old] / 255
    rows = a[769 * old:].reshape(old_buckets, 2 * old) / 64
    v[:] = 0
    v[:, :old] = rows[:, :old]                                      # one old row is broadcast to every bucket
    v[:, hidden:hidden + old] = rows[:, old:]
    c[:] = np.frombuffer(init, '>i4', old_buckets, 8 + 2 * n_old) / (255 * 64)
    base_lr = 0.0015
params = [W, b, v, c]
m1 = [np.zeros_like(p) for p in params]
m2 = [np.zeros_like(p) for p in params]

def forward(idx):
    xs = inputs(idx)
    acc = [x @ W + b for x in xs]
    hid = np.concatenate([np.clip(a, 0, 1) for a in acc], axis=1)
    row = idx % N                                   # the same formula as Network.evaluate
    bucket = np.clip((ptr[row + 1] - ptr[row] - 2) * buckets // 32, 0, buckets - 1)
    pred = 1 / (1 + np.exp(-(np.einsum('ij,ij->i', hid, v[bucket]) + c[bucket])))
    return xs, acc, hid, pred, bucket

step, epochs, batch = 0, int(os.environ.get('EPOCHS', 24)), 8192
decay = float(os.environ.get('WD', 0))              # decoupled weight decay on the weights
best = (float('inf'), None)                         # keep the epoch with the lowest held-out error
for epoch in range(epochs):
    lr = base_lr * (0.85 ** epoch) + 0.0001
    rng.shuffle(train)
    for start in range(0, len(train) - batch + 1, batch):
        idx = train[start:start + batch]
        xs, acc, hid, pred, bucket = forward(idx)
        dout = 2 * (pred - target[idx % N]) * pred * (1 - pred) / batch
        dhid = dout[:, None] * v[bucket]
        chosen = dout[:, None] * (bucket[:, None] == np.arange(buckets))      # each row's error, in its bucket
        dacc = [dhid[:, k * hidden:(k + 1) * hidden] * ((acc[k] > 0) & (acc[k] < 1)) for k in range(2)]
        grads = [xs[0].T @ dacc[0] + xs[1].T @ dacc[1], dacc[0].sum(0) + dacc[1].sum(0),
                 chosen.T @ hid, chosen.sum(0)]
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
    total = 0.0                                     # in chunks, to keep memory flat
    for start in range(0, len(test), batch):
        idx = test[start:start + batch]
        total += float(np.sum((forward(idx)[3] - target[idx % N]) ** 2))
    error = total / len(test)
    print('epoch', epoch, 'held-out error', error, flush=True)
    if error < best[0]:
        best = (error, [p.copy() for p in params])
if os.environ.get('KEEP') == 'best':        # by default the last epoch is saved; only matches decide
    W, b, v, c = best[1]
    print('kept held-out error', best[0])

q = lambda a, k: np.clip(np.round(a * k), -32768, 32767).astype('>i2').tobytes()
with open(out, 'wb') as f:
    f.write(struct.pack('>if', hidden | (buckets << 16 if buckets > 1 else 0), blend))
    f.write(q(W, 255) + q(b, 255) + q(v, 64))
    f.write(np.round(c.astype(np.float64) * 255 * 64).astype('>i4').tobytes())
