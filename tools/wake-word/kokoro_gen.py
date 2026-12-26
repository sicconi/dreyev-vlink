"""Synthesize wake-word clips with Kokoro (Apache 2.0) using random voice blends. Usage: kokoro_gen.py <kind> <out_dir> <n> <seed>"""
import os, sys, random, wave, numpy as np
from math import gcd
from scipy.signal import resample_poly
from kokoro_onnx import Kokoro
sys.path.insert(0, os.path.dirname(__file__))
from near import NEAR

POS = ["Hey Drive", "Hey Drive!", "Hey, Drive.", "Hey Drive?", "Hey Drive.", "hey drive", "Hey... Drive.", "Heyy Drive!", "Hey Drive,"]
SENT = [
    "Turn left at the next light and keep going for two miles.", "Did you remember to charge the car last night?",
    "The traffic on the highway is terrible this morning.", "Can you put on some music, something calm?",
    "We should stop for coffee at the next exit.", "My phone is almost dead, is there a charger?",
    "The weather looks great for the weekend.", "I think we missed the turn back there.",
    "How long until we get there?", "Call mom when we arrive.", "That truck has been tailgating us for a while.",
    "Let's take the scenic route along the coast.", "The battery is at seventy percent.", "Turn up the air conditioning a little.",
    "Do you know a good place for lunch around here?", "The meeting got moved to three o'clock.",
    "Watch out for the cyclist on the right.", "Hey, look at that sunset!", "Hey there, how was your day?",
    "I'll drive tomorrow if you want.", "She drives a blue hatchback.", "We drove for six hours straight.",
    "The drive-through line is way too long.", "Hey, can you hand me the sunglasses?", "Hey, did you hear that noise?",
    "Driving at night makes me tired.", "Take the exit after the bridge.", "The podcast episode is almost over.",
    "Our flight lands at nine thirty.", "Remind me to buy groceries.", "Hey Google, what's the weather?",
    "Hey Siri, call home.", "Alexa, play the news.", "This is the news at the top of the hour.",
    "And now, sports with Mike.", "Temperatures will reach the mid seventies by afternoon.",
    "Three car accident on interstate ninety-five near exit twelve.", "Hey dude, what's up?", "Hey Dave, long time no see.",
    "Hey, drivers, please slow down in the work zone.", "They drive way too fast on this road.", "What a drive that was!",
]

def blend(k, rnd, voices):
    a, b = rnd.sample(voices, 2); w = rnd.uniform(0.0, 1.0)
    return k.get_voice_style(a) * w + k.get_voice_style(b) * (1 - w), (a, b, round(w, 2))

def main():
    kind, out, n, seed = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
    os.makedirs(out, exist_ok=True)
    rnd = random.Random(seed)
    here = os.path.dirname(os.path.abspath(__file__))
    import onnxruntime as ort
    so = ort.SessionOptions(); so.intra_op_num_threads = 1; so.inter_op_num_threads = 1
    sess = ort.InferenceSession(os.path.join(here, "../kokoro/kokoro-v1.0.onnx"), so, providers=["CPUExecutionProvider"])
    k = Kokoro.from_session(sess, os.path.join(here, "../kokoro/voices-v1.0.bin"))
    voices = k.get_voices()
    en = [v for v in voices if v[0] in "ab"]
    start = len([f for f in os.listdir(out) if f.startswith(f"k{kind}_{seed}_")])
    for _ in range(start): rnd.random()
    for i in range(start, n):
        vs = en if rnd.random() < 0.75 else voices
        style, info = blend(k, rnd, vs)
        text = rnd.choice(POS) if kind == "pos" else rnd.choice(NEAR).capitalize() + rnd.choice([".", "!", "?"]) if kind == "near" else rnd.choice(SENT)
        lang = rnd.choice(["en-us", "en-us", "en-gb"])
        speed = rnd.uniform(0.75, 1.35)
        try:
            a, sr = k.create(text, voice=style, speed=speed, lang=lang)
        except Exception as e:
            print("err", e, flush=True); continue
        x = resample_poly(a.astype(np.float64), 2, 3)  # 24 kHz -> 16 kHz
        x = x / (np.max(np.abs(x)) + 1e-9) * rnd.uniform(0.2, 0.95) * 32767
        with wave.open(os.path.join(out, f"k{kind}_{seed}_{i:05d}.wav"), "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(x.astype(np.int16).tobytes())
        if i % 200 == 0: print(kind, seed, i, text, info, flush=True)

if __name__ == "__main__": main()
