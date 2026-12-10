"""Piper LibriTTS-R (904 real-recording speakers, CC BY 4.0 data) for wake-word clips.
Usage: piper_gen.py <kind> <out_dir> <n> <seed>"""
import os, sys, json, random, wave, numpy as np, onnxruntime as ort
from scipy.signal import resample_poly
import espeakng_loader
from phonemizer.backend.espeak.wrapper import EspeakWrapper
EspeakWrapper.set_library(espeakng_loader.get_library_path()); EspeakWrapper.set_data_path(espeakng_loader.get_data_path())
from phonemizer.backend import EspeakBackend
sys.path.insert(0, os.path.dirname(__file__))
from kokoro_gen import POS, SENT
from near import NEAR
D = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../piper/vits-piper-en_US-libritts_r-medium/")
cfg = json.load(open(D + "en_US-libritts_r-medium.onnx.json")); pid = cfg["phoneme_id_map"]
so = ort.SessionOptions(); so.intra_op_num_threads = 1; so.inter_op_num_threads = 1
sess = ort.InferenceSession(D + "en_US-libritts_r-medium.onnx", so, providers=["CPUExecutionProvider"])
backend = EspeakBackend("en-us", preserve_punctuation=True, with_stress=True)

def ids(text):
    ph = backend.phonemize([text], strip=True)[0]
    out = [pid["^"][0], pid["_"][0]]
    for c in ph:
        if c in pid: out += [pid[c][0], pid["_"][0]]
    return out + [pid["$"][0]]

def main():
    kind, out, n, seed = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
    os.makedirs(out, exist_ok=True); rnd = random.Random(seed)
    start = len([f for f in os.listdir(out) if f.startswith(f"p{kind}_{seed}_")])
    for i in range(start, n):
        text = rnd.choice(POS) if kind == "pos" else (rnd.choice(NEAR).capitalize() + rnd.choice([".", "!", "?"])) if kind == "near" else rnd.choice(SENT)
        x = np.array([ids(text)], np.int64)
        audio = sess.run(None, {"input": x, "input_lengths": np.array([x.shape[1]], np.int64),
                                "scales": np.array([rnd.uniform(0.4, 0.9), rnd.uniform(0.75, 1.3), rnd.uniform(0.5, 1.0)], np.float32),
                                "sid": np.array([rnd.randrange(904)], np.int64)})[0].squeeze()
        y = resample_poly(audio.astype(np.float64), 160, 441)  # 22.05 kHz -> 16 kHz
        y = y / (np.abs(y).max() + 1e-9) * rnd.uniform(0.2, 0.95) * 32767
        with wave.open(os.path.join(out, f"p{kind}_{seed}_{i:05d}.wav"), "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(y.astype(np.int16).tobytes())
        if i % 500 == 0: print(kind, i, text, flush=True)

if __name__ == "__main__": main()
