"""Negatives like the rapid-word stream: 2-4 real-mic words with 0-0.3 s gaps per 2 s window. Usage: wordseq.py <out> <seed> <n> <part> <parts>"""
import os, sys, random, numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import features as F
out, seed, n, part, parts = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]), int(sys.argv[5])
words = [f for f in F.files("sc/*/*.wav") if "_background_noise_" not in f]
random.Random(5).shuffle(words); words = (words[:16000] + words[18400:50000])[part::parts]
rnd = random.Random(seed); xs, E = [], []
def trim(c):
    e = np.abs(c) > 0.05 * np.abs(c).max(); i = np.nonzero(e)[0]
    return c[max(0, i[0] - 800):i[-1] + 800] if len(i) else c
for k in range(n):
    seq = []
    while sum(len(s) for s in seq) < F.W + 8000:
        seq.append(trim(F.load(rnd.choice(words))) * rnd.uniform(0.3, 1.0)); seq.append(np.zeros(int(16000 * rnd.uniform(0, 0.3)), np.float32))
    st = np.concatenate(seq); i = rnd.randrange(0, len(st) - F.W); xs.append(F.mix(rnd, st[i:i + F.W].copy()))
    if len(xs) == 256: E.append(F.embed(np.stack(xs))); xs = []
if xs: E.append(F.embed(np.stack(xs)))
np.savez_compressed(out, x=np.concatenate(E)); print("saved", n)
