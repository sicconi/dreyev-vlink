"""Score unused Speech Commands words per class. Usage: wordscore.py <tflite>..."""
import os, sys, glob, random, numpy as np, tensorflow as tf
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import features as F
words = [f for f in F.files("sc/*/*.wav") if "_background_noise_" not in f]
random.Random(5).shuffle(words); unused = words[50000:]
cache = os.path.join(F.WW, "feats_wordclass.npz")
if not os.path.exists(cache):
    rnd = random.Random(7); by = {}
    for f in unused: by.setdefault(f.split("/")[-2], []).append(f)
    X, L = [], []
    for k, fs in sorted(by.items()):
        xs = [F.mix(rnd, F.place(rnd, F.load(f), end_jitter=True)) for f in fs[:120]]
        X.append(F.embed(np.stack(xs))); L += [k] * len(xs)
    np.savez_compressed(cache, x=np.concatenate(X), lab=np.array(L))
d = np.load(cache); X, L = d["x"], d["lab"]
for p in sys.argv[1:]:
    it = tf.lite.Interpreter(p); it.allocate_tensors(); s = []
    for x in X:
        it.set_tensor(it.get_input_details()[0]["index"], x[None]); it.invoke(); s.append(it.get_tensor(it.get_output_details()[0]["index"])[0, 0])
    s = np.array(s); print(os.path.basename(p), "share >= 0.9 by word:",
        sorted(((k, round(float(np.mean(s[L == k] >= 0.9)), 2)) for k in set(L)), key=lambda t: -t[1])[:10])
