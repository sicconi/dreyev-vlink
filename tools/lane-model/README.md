# Lane model (TwinLiteNet)

`app/src/sideload/assets/twinlite_lanes_{a,b,c}.tflite` are TwinLiteNet (https://github.com/chequanghuy/TwinLiteNet,
MIT license) converted for LiteRT. Input: 1×360×640×3 RGB floats 0..1 (NHWC). Outputs `drivable` and
`lanes`, each 1×360×640×2 logits (channel 1 > channel 0 = yes).

The published weights were trained on BDD100K, whose license allows research / non-commercial use
only. Fine for testing; a product needs weights trained on licensed data.

How it was made:
1. `export_onnx.py <best.pth> twinlite.onnx` (model code from the repo's `model/TwinLite.py`,
   weights loaded with `weights_only=True`), opset 17.
2. With `onnxsim` on PATH (folds the Shape/Fill ops into a static graph for the GPU), `onnx2tf -i twinlite.onnx -o tfl -osd` and keep `twinlite_float32.tflite` (the float16 file from
   onnx2tf has fp16 inputs to CONV_2D that the CPU interpreter rejects).
3. `gpu_layout.py twinlite_float32.tflite twinlite_lanes.tflite`: onnx2tf leaves channel-first
   islands (TRANSPOSE, PRELU/MUL/ADD with [1,C,1,1] constants, TRANSPOSE back) that the LiteRT GPU
   delegate rejects ("PRELU: Alpha shape does not match input shape"). The pass makes them
   channel-last (53 -> 5 transposes); outputs become NHWC. It also gives an op that reads one
   tensor twice a copy for the second read (the GPU refuses that). Outputs are identical to before.
4. `split.py twinlite_lanes.tflite 114 141 twinlite_lanes`: three parts, encoder (a), attention
   (b, ops 114-141: 3-D BATCH_MATMUL/SOFTMAX that the GPU delegate refuses with "Graph
   transformations failed"), decoder (c). On the GPU setting a and c run on the GPU, b on the CPU.
   Tensors crossing a cut keep their names; LaneModel wires the parts by name. Chained output is
   identical to the single file. The op range is for this file: check it with the TFLite
   interpreter's op list if the model is re-exported.
5. Checked against PyTorch on a sample frame: both masks agree on 100% of pixels.
