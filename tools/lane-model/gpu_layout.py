"""Makes the onnx2tf TwinLiteNet model GPU-friendly.

onnx2tf leaves some parts of the graph channel-first (NCHW): a TRANSPOSE to NCHW, then
CONCATENATION / MUL / ADD / PRELU with [1,C,1,1] constants, then a TRANSPOSE back. The LiteRT
GPU delegate reads the last axis as channels, so it rejects those PRELUs ("Alpha shape does not
match input shape") and the whole model falls back to the CPU.

This pass turns each such island back to channel-last (drops both transposes, concat axis 1 -> 3,
constants [1,C,1,1] -> [1,1,1,C]). PRELUs left channel-first (next to the attention reshapes) get
their own transposes around them. Outputs become 1x360x640x2 (NHWC).

usage: gpu_layout.py in.tflite out.tflite
"""
import sys
import numpy as np
from tensorflow.lite.python import schema_py_generated as S

BO = S.BuiltinOperator
src, dst = sys.argv[1], sys.argv[2]
buf = open(src, 'rb').read()
m = S.ModelT.InitFromObj(S.Model.GetRootAsModel(buf, 0))
g = m.subgraphs[0]
code = lambda op: max(m.operatorCodes[op.opcodeIndex].builtinCode, m.operatorCodes[op.opcodeIndex].deprecatedBuiltinCode)

def const(t):
    b = m.buffers[g.tensors[t].buffer]
    return b.data is not None and len(b.data) > 0

def perm(op):
    t = g.tensors[op.inputs[1]]
    return list(np.frombuffer(bytes(m.buffers[t.buffer].data), dtype=np.int32))

def shape(t): return list(g.tensors[t].shape)

TO_NCHW, TO_NHWC = [0, 3, 1, 2], [0, 2, 3, 1]
AGNOSTIC = {BO.ADD, BO.MUL, BO.SUB, BO.PRELU, BO.CONCATENATION}

producers = {}
consumers = {}
for i, op in enumerate(g.operators):
    for t in op.outputs: producers[t] = i
    for t in op.inputs:
        if t >= 0: consumers.setdefault(t, []).append(i)
graph_out = set(g.outputs)

def nchw_const_ok(t, c):
    s = shape(t)
    return len(s) == 0 or s == [1] or (len(s) == 4 and s[0] == 1 and s[2] == 1 and s[3] == 1 and s[1] == c) or (len(s) == 1 and s[0] == 1)

# Island tensors: grow from outputs of TRANSPOSE(to NCHW) through layout-agnostic ops.
island_ops, island_tensors, bad = set(), set(), False
entry = [i for i, op in enumerate(g.operators) if code(op) == BO.TRANSPOSE and perm(op) == TO_NCHW]
# Union-find over islands so one bad member drops only its own island.
parent = {}
def find(x):
    while parent.setdefault(x, x) != x: x = parent[x]
    return x
def union(a, b): parent[find(a)] = find(b)

members = {}
work = [g.operators[i].outputs[0] for i in entry]
for i in entry: union(('t', g.operators[i].outputs[0]), ('t', g.operators[i].outputs[0]))
seen = set(work)
while work:
    t = work.pop()
    for ci in consumers.get(t, []):
        op = g.operators[ci]
        c = code(op)
        if c == BO.TRANSPOSE and perm(op) == TO_NHWC: union(('o', ci), ('t', t)); continue
        if c in AGNOSTIC and len(shape(op.outputs[0])) == 4:
            union(('o', ci), ('t', t))
            out = op.outputs[0]
            union(('t', out), ('t', t))
            for x in op.inputs:
                if x >= 0 and not const(x): union(('t', x), ('t', t))
            if out not in seen: seen.add(out); work.append(out)
        else:
            union(('bad', ci), ('t', t))

groups = {}
for k in list(parent): groups.setdefault(find(k), []).append(k)
converted_ops, converted_tensors = set(), set()
for root, ks in groups.items():
    ts = [k[1] for k in ks if k[0] == 't']; ops = [k[1] for k in ks if k[0] == 'o']
    ok = not any(k[0] == 'bad' for k in ks)
    for t in ts:
        p = producers.get(t)
        if p is None: ok = False; break
        pc = code(g.operators[p])
        if not ((pc == BO.TRANSPOSE and perm(g.operators[p]) == TO_NCHW) or p in ops): ok = False; break
    if ok:
        for o in ops:
            op = g.operators[o]
            if code(op) in AGNOSTIC:
                c = shape(op.outputs[0])[1]
                if not all(nchw_const_ok(x, c) for x in op.inputs if x >= 0 and const(x)): ok = False
    if ok: converted_ops.update(ops); converted_tensors.update(ts)

print('islands converted:', len([1 for r, ks in groups.items() if any(k[0] == 't' and k[1] in converted_tensors for k in ks)]),
      'of', len(groups), '; ops', len(converted_ops), 'tensors', len(converted_tensors))

# Rewrite: tensors NCHW -> NHWC; constants [1,C,1,1] -> [1,1,1,C]; concat axis.
for t in converted_tensors:
    s = shape(t); g.tensors[t].shape = np.array([s[0], s[2], s[3], s[1]], dtype=np.int32)
    if g.tensors[t].shapeSignature is not None: g.tensors[t].shapeSignature = np.array([s[0], s[2], s[3], s[1]], dtype=np.int32)
for o in converted_ops:
    op = g.operators[o]
    if code(op) in AGNOSTIC:
        for x in op.inputs:
            if x >= 0 and const(x) and len(shape(x)) == 4:
                c = shape(x)[1]
                # Copy the tensor so a constant shared with unconverted ops keeps its shape.
                nt = S.TensorT(); old = g.tensors[x]
                nt.shape = np.array([1, 1, 1, c], dtype=np.int32); nt.type = old.type; nt.buffer = old.buffer
                nt.name = (old.name.decode() if isinstance(old.name, bytes) else old.name) + '_nhwc'
                g.tensors.append(nt); idx = len(g.tensors) - 1
                op.inputs = [idx if y == x else y for y in op.inputs]
    if code(op) == BO.CONCATENATION:
        opt = op.builtinOptions
        if opt.axis in (1, -3): opt.axis = 3
        else: raise SystemExit('unexpected concat axis %d' % opt.axis)

# Bypass the boundary transposes: rename their output to their input everywhere.
alias = {}
drop = set()
for i, op in enumerate(g.operators):
    if code(op) != BO.TRANSPOSE: continue
    if perm(op) == TO_NCHW and op.outputs[0] in converted_tensors:
        alias[op.outputs[0]] = op.inputs[0]; drop.add(i)
    elif perm(op) == TO_NHWC and op.inputs[0] in converted_tensors:
        alias[op.outputs[0]] = op.inputs[0]; drop.add(i)
def res(t):
    while t in alias: t = alias[t]
    return t
for i, op in enumerate(g.operators):
    if i in drop: continue
    op.inputs = [res(t) if t >= 0 else t for t in op.inputs]
g.outputs = [res(t) for t in g.outputs]
g.operators = [op for i, op in enumerate(g.operators) if i not in drop]
print('transposes removed:', len(drop))

# PRELUs still channel-first: NHWC transposes around them.
def opcode_index(bc):
    for i, oc in enumerate(m.operatorCodes):
        if max(oc.builtinCode, oc.deprecatedBuiltinCode) == bc: return i
    raise SystemExit('no opcode %d' % bc)
TR = opcode_index(BO.TRANSPOSE)
def perm_tensor(p, name):
    b = S.BufferT(); b.data = np.array(p, dtype=np.int32).tobytes(); m.buffers.append(b)
    t = S.TensorT(); t.shape = np.array([4], dtype=np.int32); t.type = S.TensorType.INT32; t.buffer = len(m.buffers) - 1; t.name = name
    g.tensors.append(t); return len(g.tensors) - 1
def new_tensor(like, shp, name):
    t = S.TensorT(); t.shape = np.array(shp, dtype=np.int32); t.type = g.tensors[like].type; t.buffer = 0; t.name = name
    g.tensors.append(t); return len(g.tensors) - 1
def transpose_op(a, p, b):
    op = S.OperatorT(); op.opcodeIndex = TR; op.inputs = [a, p]; op.outputs = [b]
    op.builtinOptionsType = S.BuiltinOptions.TransposeOptions; op.builtinOptions = S.TransposeOptionsT(); return op
p_nhwc = perm_tensor(TO_NHWC, 'gpu_layout_to_nhwc'); p_nchw = perm_tensor(TO_NCHW, 'gpu_layout_to_nchw')
ops2, wrapped = [], 0
for op in g.operators:
    if code(op) == BO.PRELU and len(shape(op.inputs[1])) == 4 and shape(op.inputs[1])[1] != 1:
        x, a, y = op.inputs[0], op.inputs[1], op.outputs[0]
        n, c, h, w = shape(x)
        xi = new_tensor(x, [n, h, w, c], 'gpu_layout_prelu_in_%d' % wrapped)
        yo = new_tensor(y, [n, h, w, c], 'gpu_layout_prelu_out_%d' % wrapped)
        at = S.TensorT(); old = g.tensors[a]; at.shape = np.array([1, 1, 1, c], dtype=np.int32); at.type = old.type; at.buffer = old.buffer; at.name = 'gpu_layout_alpha_%d' % wrapped
        g.tensors.append(at); ai = len(g.tensors) - 1
        ops2.append(transpose_op(x, p_nhwc, xi))
        op.inputs = [xi, ai]; op.outputs = [yo]; ops2.append(op)
        ops2.append(transpose_op(yo, p_nchw, y))
        wrapped += 1
    else:
        ops2.append(op)
g.operators = ops2
print('PRELUs wrapped:', wrapped)

# An op that reads one tensor twice (x @ xᵀ in the channel attention) is refused by the GPU
# ("BATCH_MATMUL: Node is already a consumer of the value"): feed the second read from a copy.
RS = opcode_index(BO.RESHAPE)
ops3, copies = [], 0
for op in g.operators:
    seen_in = set()
    for k, t in enumerate(list(op.inputs)):
        if t < 0: continue
        if t in seen_in:
            shp = shape(t)
            b2 = S.BufferT(); b2.data = np.array(shp, dtype=np.int32).tobytes(); m.buffers.append(b2)
            st = S.TensorT(); st.shape = np.array([len(shp)], dtype=np.int32); st.type = S.TensorType.INT32; st.buffer = len(m.buffers) - 1; st.name = 'gpu_layout_copy_shape_%d' % copies
            g.tensors.append(st); si = len(g.tensors) - 1
            ct = new_tensor(t, shp, 'gpu_layout_copy_%d' % copies); copies += 1
            r = S.OperatorT(); r.opcodeIndex = RS; r.inputs = [t, si]; r.outputs = [ct]
            r.builtinOptionsType = S.BuiltinOptions.ReshapeOptions; ro = S.ReshapeOptionsT(); ro.newShape = list(shp); r.builtinOptions = ro
            ops3.append(r)
            op.inputs = [ct if j == k else x for j, x in enumerate(op.inputs)]
        seen_in.add(t)
    ops3.append(op)
g.operators = ops3
print('duplicate inputs copied:', copies)

b = S.flatbuffers.Builder(1024) if hasattr(S, 'flatbuffers') else None
import flatbuffers
fb = flatbuffers.Builder(1024)
fb.Finish(m.Pack(fb), file_identifier=b'TFL3')
open(dst, 'wb').write(fb.Output())
