import sys, numpy as np, tensorflow as tf
WW = sys.argv[1]
def fires(fs, th, pat=2):
    run = np.convolve((fs >= th).astype(int), np.ones(pat), "valid") >= pat; n, last = 0, -100
    for i in np.nonzero(run)[0]:
        if i - last > 25: n += 1
        last = i
    return n
for p in sys.argv[2:]:
    it = tf.lite.Interpreter(p); it.allocate_tensors()
    for name in ("feats_fa.npz", "feats_fa_sent.npz"):
        d = np.load(WW + "/" + name); st, mins = d["stream"], float(d["minutes"]); s = []
        for i in range(len(st) - 15):
            it.set_tensor(it.get_input_details()[0]["index"], st[i:i + 16][None]); it.invoke(); s.append(it.get_tensor(it.get_output_details()[0]["index"])[0, 0])
        s = np.array(s); print(p.split("/")[-1], name, " ".join(f"th{th}:{fires(s, th) / mins * 60:.1f}/h" for th in (0.5, 0.9, 0.97, 0.99)))
