"""Cuts the lane model in three so the GPU never sees the attention block.

The LiteRT GPU delegate can't take TwinLiteNet's attention (3-D BATCH_MATMUL / SOFTMAX over a
3600x3600 map: "Graph transformations failed"), and one refused part sends the whole model to the
CPU. So: part A (encoder, GPU) -> part B (attention, CPU) -> part C (decoder, GPU). Tensors that
cross a cut keep their names, which the app uses to wire the parts together.

usage: split.py model.tflite first_attention_op last_attention_op out_prefix
"""
import sys
import numpy as np
import flatbuffers
from tensorflow.lite.python import schema_py_generated as S

src, lo, hi, prefix = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
buf = open(src, 'rb').read()

def load():
    return S.ModelT.InitFromObj(S.Model.GetRootAsModel(buf, 0))

m0 = load(); g0 = m0.subgraphs[0]
n = len(g0.operators)
parts = {'a': range(0, lo), 'b': range(lo, hi + 1), 'c': range(hi + 1, n)}
produced = {}
for i, op in enumerate(g0.operators):
    for t in op.outputs: produced[t] = i
def part_of(i): return next(k for k, r in parts.items() if i in r)
def is_const(m, t):
    b = m.buffers[m.subgraphs[0].tensors[t].buffer]
    return b.data is not None and len(b.data) > 0

for name, r in parts.items():
    m = load(); g = m.subgraphs[0]
    ops = [g.operators[i] for i in r]
    used_in = set(t for op in ops for t in op.inputs if t >= 0)
    made = set(t for op in ops for t in op.outputs)
    # Inputs: read here, not made here, not constant.
    ins = sorted(t for t in used_in if t not in made and not is_const(m, t))
    # Outputs: made here and read by a later part, or a graph output.
    later = set()
    for i, op in enumerate(g0.operators):
        if i > r[-1]:
            later.update(t for t in op.inputs if t >= 0)
    outs = sorted(t for t in made if t in later or t in set(g0.outputs))
    # Keep only the tensors and buffers this part uses.
    keep = sorted(used_in | made)
    tmap = {t: k for k, t in enumerate(keep)}
    bufs = [S.BufferT()]; bmap = {0: 0}
    tensors = []
    for t in keep:
        tt = g.tensors[t]
        if tt.buffer not in bmap:
            bmap[tt.buffer] = len(bufs); bufs.append(m.buffers[tt.buffer])
        tt.buffer = bmap[tt.buffer]
        tensors.append(tt)
    for op in ops:
        op.inputs = [tmap[t] if t >= 0 else t for t in op.inputs]
        op.outputs = [tmap[t] for t in op.outputs]
    g.tensors = tensors; g.operators = ops
    g.inputs = [tmap[t] for t in ins]; g.outputs = [tmap[t] for t in outs]
    m.buffers = bufs
    m.metadata = None; m.signatureDefs = None
    fb = flatbuffers.Builder(1024); fb.Finish(m.Pack(fb), file_identifier=b'TFL3')
    out = '%s_%s.tflite' % (prefix, name)
    open(out, 'wb').write(fb.Output())
    nm = lambda t: (g0.tensors[t].name.decode() if isinstance(g0.tensors[t].name, bytes) else g0.tensors[t].name)
    print(out, len(ops), 'ops; in', [nm(t) for t in ins], '; out', [nm(t) for t in outs])
