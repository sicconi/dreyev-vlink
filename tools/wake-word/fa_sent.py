"""Continuous other-speaker sentences in road noise -> embedding stream (feats_fa_sent.npz)."""
import os, sys, glob, random, numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import features as F
rnd = random.Random(4); parts = []
for f in sorted(glob.glob(F.WW + "/fa_sent/*.wav")):
    c = F.load(f); parts.append(c / (np.abs(c).max() + 1e-9) * rnd.uniform(6000, 20000)); parts.append(np.zeros(int(16000 * rnd.uniform(0.15, 0.8)), np.float32))
st = np.concatenate(parts); st = st + F.road_noise(rnd, len(st)) * 600
embs = []; blk = 16000 * 60
for i in range(0, len(st) - F.W, blk):
    seg = st[max(0, i - 12160):i + blk].astype(np.float32)
    m = F.mel.run(None, {F.mel.get_inputs()[0].name: seg[None]})[0].squeeze() / 10 + 2
    wins = np.stack([m[j:j + 76] for j in range(0, m.shape[0] - 75, 8)])[:, :, :, None].astype(np.float32)
    e = F.emb.run(None, {F.emb.get_inputs()[0].name: wins})[0].reshape(-1, 96); embs.append(e if i == 0 else e[10:])
E = np.concatenate(embs); print("minutes", len(st) / 16000 / 60, E.shape)
np.savez_compressed(F.WW + "/feats_fa_sent.npz", stream=E, minutes=len(st) / 16000 / 60)
