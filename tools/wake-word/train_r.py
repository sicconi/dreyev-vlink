"""Personal "Hey Drive": generic data + Roberto's takes. Usage: train_r.py <out.tflite> <fold: odd|even|all> [rob_weight]"""
import os, sys, numpy as np, tensorflow as tf
WW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../ww")
ld = lambda f: np.load(os.path.join(WW, f))
fold = sys.argv[2]; rw = float(sys.argv[3]) if len(sys.argv) > 3 else 3.0
use_generic_pos = os.environ.get("GENERIC_POS", "1") == "1"
pos = np.concatenate([ld(f)["x"] for f in sorted(os.listdir(WW)) if f.startswith("feats_pos")])
neg = np.concatenate([ld(f)["x"] for f in sorted(os.listdir(WW)) if f.startswith("feats_neg") or (f.startswith("feats_wseq") and os.environ.get("WSEQ", "1") == "1")])
def held(t):  # held-out takes: odd or even numbered takes of the second session
    if fold == "all": return False
    n = int(t[:2]); return t.endswith("2302") and (n % 2 == (1 if fold == "odd" else 0))
rp, rn, rtp = [], [], []
for f in ("feats_rob_a.npz", "feats_rob_b.npz"):
    d = ld(f); h = np.array([held(t) for t in d["take"]])
    rp.append(d["pos"][~h]); rtp.append(d["pos"][h])
    ng = d["neg"]; halves = len(ng) - 1440
    talk23, talk20 = ng[halves:halves + 720], ng[halves + 720:]
    rn += [ng[:halves], talk20] + ([] if fold != "all" else [talk23])   # 2302 talk is the held-out talk
rp, rn, rtp = np.concatenate(rp), np.concatenate(rn), np.concatenate(rtp) if fold != "all" else None
if not use_generic_pos: pos = pos[:0]
X = np.concatenate([pos, rp, neg, rn]); y = np.concatenate([np.ones(len(pos) + len(rp)), np.zeros(len(neg) + len(rn))]).astype(np.float32)
wpos = (len(neg) + len(rn)) / (len(pos) + rw * len(rp))
sw = np.concatenate([np.full(len(pos), wpos), np.full(len(rp), wpos * rw), np.full(len(neg), 3.0), np.full(len(rn), 3.0 * rw)]).astype(np.float32)
rng = np.random.default_rng(0); idx = rng.permutation(len(X)); X, y, sw = X[idx], y[idx], sw[idx]
nv = len(X) // 10
print("generic pos", len(pos), "rob pos", len(rp), "neg", len(neg), "rob neg", len(rn), "held-out rob pos", 0 if rtp is None else len(rtp))
tf.keras.utils.set_random_seed(1)
m = tf.keras.Sequential([tf.keras.Input((16, 96)), tf.keras.layers.Flatten()])
for u in (64, 64):
    m.add(tf.keras.layers.Dense(u)); m.add(tf.keras.layers.LayerNormalization()); m.add(tf.keras.layers.ReLU()); m.add(tf.keras.layers.Dropout(0.2))
m.add(tf.keras.layers.Dense(1, activation="sigmoid"))
m.compile(tf.keras.optimizers.Adam(1e-3), "binary_crossentropy")
m.fit(X[nv:], y[nv:], sample_weight=sw[nv:], validation_data=(X[:nv], y[:nv], sw[:nv]), epochs=30, batch_size=256, verbose=0,
      callbacks=[tf.keras.callbacks.ReduceLROnPlateau(patience=3, factor=0.5), tf.keras.callbacks.EarlyStopping(patience=6, restore_best_weights=True)])
fa = ld("feats_fa.npz"); stream, minutes = fa["stream"], float(fa["minutes"]); m.save(sys.argv[1] + ".keras")
fs = m.predict(np.stack([stream[i:i + 16] for i in range(len(stream) - 15)]), batch_size=4096, verbose=0).ravel()
ps = None if rtp is None else m.predict(rtp, verbose=0).ravel()
gp = m.predict(ld("feats_testpos.npz")["x"], verbose=0).ravel()
for th in (0.9, 0.97, 0.99):
    hit = (fs >= th).astype(int); run = np.convolve(hit, np.ones(2), "valid") >= 2
    fires, last = 0, -100
    for i in np.nonzero(run)[0]:
        if i - last > 25: fires += 1
        last = i
    print(f"th {th}: other speakers' false wakes/h {fires / minutes * 60:.2f}; Roberto held-out window recall {'-' if ps is None else round(float(np.mean(ps >= th)), 3)}; Gemini voices {np.mean(gp >= th):.2f}")
open(sys.argv[1], "wb").write(tf.lite.TFLiteConverter.from_keras_model(m).convert()); print("saved", sys.argv[1])
