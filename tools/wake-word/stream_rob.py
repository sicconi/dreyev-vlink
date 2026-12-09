"""Phone pipeline on: Roberto's held-out raw takes (whole 2.5 s recordings) between other speech in road noise,
then his held-out talk (false wakes on his own voice). Usage: stream_rob.py <tflite> <odd|even> <th> <pat> [noise]"""
import os, sys, glob, random, wave, numpy as np, tensorflow as tf
sys.path.insert(0, os.path.dirname(__file__))
from features import road_noise
WW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../ww")
def load(p):
    w = wave.open(p); return np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32)
fold, th, pat = sys.argv[2], float(sys.argv[3]), int(sys.argv[4]); nz = float(sys.argv[5]) if len(sys.argv) > 5 else 300
takes = [f for f in sorted(glob.glob(WW + "/roberto/hey-drive-*-2302.wav")) if int(os.path.basename(f)[10:12]) % 2 == (1 if fold == "odd" else 0)]
other = sorted(glob.glob(WW + "/sc/*/*.wav")); random.Random(9).shuffle(other); rnd = random.Random(3)
parts, marks, t = [], [], 0
for rep in range(3):   # each take three times at different loudness
    for i, p in enumerate(takes):
        for f in other[(rep * 40 + i) * 3:(rep * 40 + i) * 3 + 3]:
            c = load(f) * rnd.uniform(0.3, 1.0); parts.append(c); t += len(c)
        c = load(p) * [1.0, 0.5, 2.0][rep]; parts.append(c); marks.append((t, t + len(c), os.path.basename(p))); t += len(c)
        parts.append(np.zeros(16000, np.float32)); t += 16000
n_takes_end = t
talk = load(WW + "/roberto/talk-20261208-2302.wav"); parts.append(talk); t += len(talk)
st = np.concatenate(parts); st = st + road_noise(rnd, len(st)) * nz; st = np.clip(st, -32768, 32767).astype(np.int16)
mel = tf.lite.Interpreter(WW + "/feat/melspectrogram.tflite"); mel.resize_tensor_input(0, [1, 1760]); mel.allocate_tensors()
emb = tf.lite.Interpreter(WW + "/feat/embedding_model.tflite"); emb.allocate_tensors()
cls = tf.lite.Interpreter(sys.argv[1]); cls.allocate_tensors()
def run(it, x):
    it.set_tensor(it.get_input_details()[0]["index"], x); it.invoke(); return it.get_tensor(it.get_output_details()[0]["index"])
raw = np.zeros(1760, np.float32); frames, feats, hits, fires, last = [], [], 0, [], -10**9
for i in range(0, len(st) - 1280, 1280):
    raw[:480] = raw[1280:]; raw[480:] = st[i:i + 1280]
    frames += list(run(mel, raw[None].astype(np.float32)).reshape(-1, 32) / 10 + 2); frames = frames[-76:]
    if len(frames) < 76: continue
    feats.append(run(emb, np.array(frames, np.float32)[None, :, :, None]).reshape(96)); feats = feats[-16:]
    if len(feats) < 16: continue
    s = run(cls, np.array(feats, np.float32)[None])[0, 0]
    hits = hits + 1 if s >= th else 0
    if hits >= pat and i - last > 24000: fires.append(i); last = i; hits = 0
ok = [any(a <= f <= b + 16000 for f in fires) for a, b, _ in marks]
false = [f for f in fires if not any(a <= f <= b + 16000 for a, b, _ in marks)]
ft = sum(f >= n_takes_end for f in false)
print(f"th {th} pat {pat} noise {nz}: caught {sum(ok)}/{len(marks)} held-out takes (normal {sum(ok[:len(takes)])}/{len(takes)}, soft {sum(ok[len(takes):2*len(takes)])}, loud {sum(ok[2*len(takes):])}); "
      f"false wakes: {len(false) - ft} in other speech ({(n_takes_end/16000/60):.1f} min), {ft} in his 1 min talk; missed {[m[2][10:12] for m, k in zip(marks[:len(takes)], ok) if not k]}")
