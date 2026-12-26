"""Run the exact phone pipeline (WakeWord.kt) on a test stream: Gemini-voice "Hey Drive" clips in road
noise between other speech. Usage: stream_check.py <hey_drive.tflite> <threshold> <patience>"""
import os, sys, glob, random, wave, numpy as np, tensorflow as tf
sys.path.insert(0, os.path.dirname(__file__))
WW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../ww")
def load(p):
    w = wave.open(p); return np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32)
from features import road_noise
rnd = random.Random(3)
pos = sorted(glob.glob(WW + "/pos_ok/*.wav")); other = sorted(glob.glob(WW + "/sc/*/*.wav")); random.Random(9).shuffle(other)
parts, marks, t = [], [], 0
for i, p in enumerate(pos):
    for f in other[i * 4:i * 4 + 4]:
        c = load(f); parts.append(c); t += len(c)
    gap = np.zeros(8000, np.float32); parts.append(gap); t += len(gap)
    c = load(p); c = c / np.abs(c).max() * 15000; parts.append(c); marks.append((t, t + len(c))); t += len(c)
    gap = np.zeros(16000, np.float32); parts.append(gap); t += len(gap)
st = np.concatenate(parts); st = st + road_noise(rnd, len(st)) * 800; st = np.clip(st, -32768, 32767).astype(np.int16)

mel = tf.lite.Interpreter(WW + "/feat/melspectrogram.tflite"); mel.resize_tensor_input(0, [1, 1760]); mel.allocate_tensors()
emb = tf.lite.Interpreter(WW + "/feat/embedding_model.tflite"); emb.allocate_tensors()
cls = tf.lite.Interpreter(sys.argv[1]); cls.allocate_tensors()
th, pat = float(sys.argv[2]), int(sys.argv[3])
raw = np.zeros(1760, np.float32); frames, feats, hits, fires, last = [], [], 0, [], -10**9
def run(it, x):
    it.set_tensor(it.get_input_details()[0]["index"], x); it.invoke(); return it.get_tensor(it.get_output_details()[0]["index"])
for i in range(0, len(st) - 1280, 1280):
    raw[:480] = raw[1280:]; raw[480:] = st[i:i + 1280]
    m = run(mel, raw[None].astype(np.float32)).reshape(-1, 32) / 10 + 2
    frames += list(m); frames = frames[-76:]
    if len(frames) < 76: continue
    feats.append(run(emb, np.array(frames, np.float32)[None, :, :, None]).reshape(96)); feats = feats[-16:]
    if len(feats) < 16: continue
    s = run(cls, np.array(feats, np.float32)[None])[0, 0]
    hits = hits + 1 if s >= th else 0
    if hits >= pat and i - last > 32000: fires.append(i); last = i; hits = 0
caught = sum(any(a - 4000 <= f <= b + 24000 for f in fires) for a, b in marks)
false = sum(not any(a - 4000 <= f <= b + 24000 for a, b in marks) for f in fires)
print(f"stream {len(st)/16000/60:.1f} min: caught {caught}/{len(marks)} Gemini-voice 'Hey Drive', false wakes {false}")
