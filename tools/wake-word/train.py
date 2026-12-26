"""Train the "Hey Drive" classifier on 16 x 96 embeddings and export TFLite. Usage: train.py <out.tflite>"""
import os, sys, numpy as np, tensorflow as tf
WW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../ww")
ld = lambda f: np.load(os.path.join(WW, f))
pos = np.concatenate([ld(f)["x"] for f in sorted(os.listdir(WW)) if f.startswith("feats_pos")])
neg = np.concatenate([ld(f)["x"] for f in sorted(os.listdir(WW)) if f.startswith("feats_neg")])
tpos = ld("feats_testpos.npz")["x"]; fa = ld("feats_fa.npz"); stream, minutes = fa["stream"], float(fa["minutes"])
rng = np.random.default_rng(0)
X = np.concatenate([pos, neg]); y = np.concatenate([np.ones(len(pos)), np.zeros(len(neg))]).astype(np.float32)
idx = rng.permutation(len(X)); X, y = X[idx], y[idx]
nv = len(X) // 10; Xv, yv, Xt, yt = X[:nv], y[:nv], X[nv:], y[nv:]
print("pos", len(pos), "neg", len(neg), "test pos", len(tpos), "fa min", round(minutes, 1))

tf.keras.utils.set_random_seed(1)
inp = tf.keras.Input((16, 96), batch_size=1, name="features")
h = tf.keras.layers.Flatten()(inp)
for u in (64, 64):
    h = tf.keras.layers.Dense(u)(h); h = tf.keras.layers.LayerNormalization()(h); h = tf.keras.layers.ReLU()(h)
    h = tf.keras.layers.Dropout(0.2)(h)
out = tf.keras.layers.Dense(1, activation="sigmoid")(h)
train_model = tf.keras.Model(tf.keras.Input((16, 96)), None) if False else None
m = tf.keras.Sequential([tf.keras.Input((16, 96))] + [l for l in tf.keras.Model(inp, out).layers[1:]])
w = len(neg) / len(pos)
m.compile(tf.keras.optimizers.Adam(1e-3), "binary_crossentropy", metrics=[tf.keras.metrics.Recall(name="rec"), tf.keras.metrics.Precision(name="prec")])
# Negatives matter more: a false wake while driving is worse than repeating "Hey Drive".
m.fit(Xt, yt, validation_data=(Xv, yv), epochs=40, batch_size=256, class_weight={0: 3.0, 1: w}, verbose=2,
      callbacks=[tf.keras.callbacks.ReduceLROnPlateau(patience=4, factor=0.5), tf.keras.callbacks.EarlyStopping(patience=8, restore_best_weights=True)])

wins = np.stack([stream[i:i + 16] for i in range(len(stream) - 15)])
fs = m.predict(wins, batch_size=2048, verbose=0).ravel(); ps = m.predict(tpos, verbose=0).ravel()
for th in (0.5, 0.7, 0.8, 0.9, 0.95):
    for pat in (1, 2, 3):
        hit = (fs >= th).astype(int); run = np.convolve(hit, np.ones(pat), "valid") >= pat
        fires = 0; last = -100
        for i in np.nonzero(run)[0]:
            if i - last > 25: fires += 1
            last = i
        print(f"th {th} patience {pat}: false wakes/hour {fires / minutes * 60:.2f}, recall on unseen Gemini voices {np.mean(ps >= th):.2f}")
conv = tf.lite.TFLiteConverter.from_keras_model(m)
open(sys.argv[1], "wb").write(conv.convert()); print("saved", sys.argv[1])
