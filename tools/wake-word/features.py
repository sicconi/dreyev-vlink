"""Build augmented 2 s windows and openWakeWord embeddings (16 x 96 per window).
Usage: features.py <out.npz> <seed> pos|neg  (reads clip folders under ww/)"""
import os, sys, glob, random, wave, time, numpy as np, onnxruntime as ort
from scipy.signal import lfilter, butter, fftconvolve
W = 32000
HERE = os.path.dirname(os.path.abspath(__file__)); WW = os.path.join(HERE, "../ww")

def load(p):
    w = wave.open(p); x = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32)
    assert w.getframerate() == 16000, p
    return x

so = ort.SessionOptions(); so.intra_op_num_threads = 2
mel = ort.InferenceSession(os.path.join(WW, "feat/melspectrogram.onnx"), so, providers=["CPUExecutionProvider"])
emb = ort.InferenceSession(os.path.join(WW, "feat/embedding_model.onnx"), so, providers=["CPUExecutionProvider"])

def embed(batch):  # batch: [n, W] float32 (int16 scale) -> [n, 16, 96]
    out = []
    for x in batch:
        m = mel.run(None, {mel.get_inputs()[0].name: x[None].astype(np.float32)})[0].squeeze() / 10 + 2   # [frames, 32]
        wins = np.stack([m[i:i + 76] for i in range(0, m.shape[0] - 75, 8)])[:, :, :, None].astype(np.float32)
        e = emb.run(None, {emb.get_inputs()[0].name: wins})[0].reshape(-1, 96)
        out.append(e[-16:])
    return np.stack(out)

NOISES = [load(p) for p in glob.glob(os.path.join(WW, "sc/_background_noise_/*.wav"))]

def road_noise(rnd, n):
    # Brown-ish rumble plus tire hiss: what a phone hears in a moving car.
    w = np.random.default_rng(rnd.randrange(1 << 30)).standard_normal(n + 4000)
    b, a = butter(2, rnd.uniform(150, 600) / 8000, "low"); rum = lfilter(b, a, w)[4000:]
    b, a = butter(2, [rnd.uniform(1000, 2000) / 8000, rnd.uniform(3000, 6000) / 8000], "band"); hiss = lfilter(b, a, w)[4000:]
    return rum / (rum.std() + 1e-9) + rnd.uniform(0, 0.5) * hiss / (hiss.std() + 1e-9)

def noise(rnd, n):
    if rnd.random() < 0.5: return road_noise(rnd, n)
    src = rnd.choice(NOISES); i = rnd.randrange(0, len(src) - n); return src[i:i + n] / (src[i:i + n].std() + 1e-9)

def reverb(rnd, x):
    if rnd.random() < 0.4: return x
    n = int(16000 * rnd.uniform(0.05, 0.3))
    ir = np.random.default_rng(rnd.randrange(1 << 30)).standard_normal(n) * np.exp(-np.arange(n) / (n / 5)); ir[0] = 1 / rnd.uniform(0.3, 1.0)
    y = fftconvolve(x, ir)[:len(x)]; return y / (np.abs(y).max() + 1e-9) * np.abs(x).max()

def colour(rnd, x):
    if rnd.random() < 0.5: return x
    b, a = butter(2, [rnd.uniform(80, 300) / 8000, rnd.uniform(3500, 7500) / 8000], "band"); return lfilter(b, a, x)

def place(rnd, clip, end_jitter=True):
    """Clip in a 2 s window; positives end 0.05-0.35 s before the window end (as the streaming detector sees them)."""
    clip = clip[:W]; out = np.zeros(W, np.float32)
    if end_jitter:
        end = W - int(16000 * rnd.uniform(0.05, 0.35)); start = max(0, end - len(clip)); out[start:end] = clip[-(end - start):]
    else:
        start = rnd.randrange(0, W - len(clip) + 1); out[start:start + len(clip)] = clip
    return out

def mix(rnd, x):
    x = colour(rnd, reverb(rnd, x))
    rms = np.sqrt(np.mean(x[x != 0] ** 2)) if np.any(x) else 1000.0
    snr = rnd.uniform(-2, 25)
    nz = noise(rnd, W) * rms / (10 ** (snr / 20)) if rnd.random() < 0.85 else 0
    y = x + nz
    y = y / (np.abs(y).max() + 1e-9) * rnd.uniform(0.05, 0.9) * 32767
    return y.astype(np.float32)

def files(*pats): return sorted(f for p in pats for f in glob.glob(os.path.join(WW, p)) if os.path.getsize(f) > 2000 and time.time() - os.path.getmtime(f) > 20)

def main():
    out, seed, kind = sys.argv[1], int(sys.argv[2]), sys.argv[3]
    rnd = random.Random(seed)
    class Acc(list):   # embeds every 256 windows so raw audio never piles up in memory
        def __init__(self): super().__init__(); self.out = []; self.n = 0
        def append(self, x):
            super().append(x)
            if len(self) >= 256: self.flush()
        def flush(self):
            if len(self): self.out.append(embed(np.stack(self))); self.n += len(self); self.clear()
    xs = Acc()
    if kind == "pos":   # Kokoro positives, 3 augmentations each
        part = int(os.environ.get("PART", "0")); parts = int(os.environ.get("PARTS", "1"))
        for f in files("kpos/*.wav", "ppos/*.wav")[part::parts]:
            c = load(f)
            for _ in range(3): xs.append(mix(rnd, place(rnd, c)))
    elif kind == "test_pos":  # Gemini voices: a different TTS, never trained on
        for f in files("pos_ok/*.wav"):
            c = load(f)
            for _ in range(5): xs.append(mix(rnd, place(rnd, c)))
    elif kind == "neg":
        part = int(os.environ.get("PART", "0")); parts = int(os.environ.get("PARTS", "1"))
        near = files("knear/*.wav", "pnear/*.wav")[part::parts]; sent = files("ksent/*.wav", "psent/*.wav")[part::parts]
        words = [f for f in files("sc/*/*.wav") if "_background_noise_" not in f]
        random.Random(5).shuffle(words); words = words[:16000] + words[18400:50000]; words = words[part::parts]
        for f in near:
            c = load(f)
            for _ in range(2): xs.append(mix(rnd, place(rnd, c, end_jitter=rnd.random() < 0.6)))
        for f in sent:   # several windows from each sentence
            c = load(f)
            for _ in range(3):
                if len(c) > W: i = rnd.randrange(0, len(c) - W); xs.append(mix(rnd, c[i:i + W].copy()))
                else: xs.append(mix(rnd, place(rnd, c, end_jitter=False)))
        for i in range(0, len(words) - 2, 2):   # two real speakers' words per window
            a, b = load(words[i]), load(words[i + 1])
            x = np.zeros(W, np.float32); x[:len(a)] += a[:16000]; x[16000:16000 + len(b[:16000])] += b[:16000]
            xs.append(mix(rnd, x))
        for f in files("kpos/*.wav")[:400][part::parts] + files("ppos/*.wav")[:1600][part::parts]:  # half a phrase: only "hey" or only "drive" is not the wake word
            c = load(f); h = len(c) // 2
            xs.append(mix(rnd, place(rnd, c[:int(h * 0.9)]))); xs.append(mix(rnd, place(rnd, c[int(h * 1.1):])))
        for _ in range(3000 // parts): xs.append(mix(rnd, np.zeros(W, np.float32) + np.random.default_rng(rnd.randrange(1 << 30)).standard_normal(W).astype(np.float32)))
    elif kind == "fa":   # ~40 min of other speakers' words in road noise, embedded every 80 ms like the phone does
        words = [f for f in files("sc/*/*.wav") if "_background_noise_" not in f]
        random.Random(5).shuffle(words); words = words[16000:16000 + 2400]
        parts = []
        for f in words:
            c = load(f); parts.append(c * rnd.uniform(0.3, 1.0)); parts.append(np.zeros(int(16000 * rnd.uniform(0.0, 0.3)), np.float32))
        st = np.concatenate(parts); st = st / (np.abs(st).max() + 1e-9) * 20000
        st = st + road_noise(rnd, len(st)) * 600
        embs = []
        blk = 16000 * 60
        for i in range(0, len(st) - W, blk):
            seg = st[max(0, i - 12160):i + blk].astype(np.float32)   # 12160 = 76 mel frames of overlap
            m = mel.run(None, {mel.get_inputs()[0].name: seg[None]})[0].squeeze() / 10 + 2
            wins = np.stack([m[j:j + 76] for j in range(0, m.shape[0] - 75, 8)])[:, :, :, None].astype(np.float32)
            e = emb.run(None, {emb.get_inputs()[0].name: wins})[0].reshape(-1, 96)
            embs.append(e if i == 0 else e[10:])
        E = np.concatenate(embs); print("fa stream", len(st) / 16000 / 60, "min", E.shape)
        np.savez_compressed(out, stream=E.astype(np.float32), minutes=len(st) / 16000 / 60); return
    xs.flush(); E = np.concatenate(xs.out); print(kind, E.shape, flush=True)
    np.savez_compressed(out, x=E.astype(np.float32)); print("saved", E.shape)

if __name__ == "__main__": main()
