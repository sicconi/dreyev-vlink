# Lane model (TwinLiteNet)

`app/src/main/assets/twinlite_lanes.tflite` is TwinLiteNet (https://github.com/chequanghuy/TwinLiteNet,
MIT license) converted for LiteRT. Input: 1×360×640×3 RGB floats 0..1 (NHWC). Outputs `drivable` and
`lanes`, each 1×2×360×640 logits (channel 1 > channel 0 = yes).

The published weights were trained on BDD100K, whose license allows research / non-commercial use
only. Fine for testing; a product needs weights trained on licensed data.

How it was made:
1. `export_onnx.py <best.pth> twinlite.onnx` (model code from the repo's `model/TwinLite.py`,
   weights loaded with `weights_only=True`), opset 17.
2. With `onnxsim` on PATH (folds the Shape/Fill ops into a static graph for the GPU), `onnx2tf -i twinlite.onnx -o tfl -osd` and keep `twinlite_float32.tflite` (the float16 file from
   onnx2tf has fp16 inputs to CONV_2D that the CPU interpreter rejects).
3. Checked against PyTorch on a sample frame: both masks agree on 100% of pixels.
