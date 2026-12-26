"""Roberto's own takes -> segmented clips, augmented windows per take (pos), half-phrase + talk windows (neg).
Usage: roberto_feats.py <out.npz> <seed> <aug_per_take>"""
import os, sys, glob, random, numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import features as F
R = os.path.join(F.WW, "roberto")

def segment(x):
    fr = x[:len(x) // 320 * 320].reshape(-1, 320); e = 10 * np.log10((fr ** 2).mean(1) + 1e-3)
    nf = np.percentile(e, 10); act = e > nf + 12
    # clusters, merge gaps < 0.4 s, choose the one with the most energy
    idx = np.nonzero(act)[0]
    if not len(idx): return None
    cl = [[idx[0], idx[0]]]
    for i in idx[1:]:
        if i - cl[-1][1] <= 20: cl[-1][1] = i
        else: cl.append([i, i])
    best = max(cl, key=lambda c: (10 ** (e[c[0]:c[1] + 1] / 10)).sum())
    a, b = max(0, best[0] * 320 - 2400), min(len(x), (best[1] + 1) * 320 + 2400)
    return a, b, best[1] + 1 >= len(e) - 1

def clips():
    out = {}
    for f in sorted(glob.glob(R + "/hey-drive-*.wav")):
        x = F.load(f); s = segment(x)
        name = os.path.basename(f)[10:-4]
        if s is None: print("skip (silent)", name); continue
        a, b, cut = s
        if cut and (b - a) < 16000 * 0.7: print("skip (cut at end)", name, (b - a) / 16000); continue
        out[name] = x[a:b]
    return out

def main():
    outp, seed, n = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]); rnd = random.Random(seed)
    cs = clips(); print("takes used", len(cs), {k: round(len(v) / 16000, 2) for k, v in cs.items()})
    P, T = [], []
    for k, c in cs.items():
        xs = [F.mix(rnd, F.place(rnd, c * rnd.uniform(0.5, 1.5))) for _ in range(n)]
        P.append(F.embed(np.stack(xs))); T += [k] * n
    N = []
    for k, c in cs.items():   # only part of the phrase is not the wake word
        h = len(c) // 2; xs = []
        for _ in range(n // 8):
            xs.append(F.mix(rnd, F.place(rnd, c[:int(h * rnd.uniform(0.7, 0.95))])))
            xs.append(F.mix(rnd, F.place(rnd, c[int(h * rnd.uniform(1.05, 1.3)):])))
        N.append(F.embed(np.stack(xs)))
    for f in glob.glob(R + "/talk-*.wav"):   # his normal talk
        t = F.load(f); xs = []
        for _ in range(n * 6):
            i = rnd.randrange(0, len(t) - F.W); xs.append(F.mix(rnd, t[i:i + F.W].copy()))
            if len(xs) >= 256: N.append(F.embed(np.stack(xs))); xs = []
        if xs: N.append(F.embed(np.stack(xs)))
    np.savez_compressed(outp, pos=np.concatenate(P), take=np.array(T), neg=np.concatenate(N))
    print("pos", sum(len(p) for p in P), "neg", sum(len(q) for q in N))

if __name__ == "__main__": main()
