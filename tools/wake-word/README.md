# "Hey Drive" wake-word model

`app/src/sideload/assets/wakeword/hey_drive.tflite` is a small classifier on top of the openWakeWord
feature models (`melspectrogram.tflite`, `embedding_model.tflite`, Apache 2.0): input [1,16,96]
(16 speech embeddings = 1.3 s), output one sigmoid score. `WakeWord.kt` runs the same pipeline on the phone.

Data (kept outside the repo, under `ww/` next to this folder):
- `kpos/`, `ppos/`: synthetic "Hey Drive" (Kokoro voices via `kokoro_gen.py`, Piper LibriTTS-R 904 speakers via `piper_gen.py`)
- `knear/`, `pnear/`, `ksent/`, `psent/`: near-miss phrases and sentences (negatives)
- `sc/`: Google Speech Commands v0.02 (negatives, background noise)
- `roberto/`: the driver's own takes + talk from Settings > "Teach Hey Drive your voice"

Steps:
1. `features.py feats_pos_a.npz 1 pos` (and neg, fa, test_pos) -> augmented embeddings
2. `roberto_feats.py feats_rob_a.npz 11 120` (and b, seed 23) -> the driver's takes (36 of 40 usable) and talk
3. `wordseq.py feats_wseq_N.npz ...` -> rapid word sequences (cut false wakes 80 -> 15 per hour)
4. `train_r.py out.tflite odd|even|all 1` -> trains; odd/even hold out half of session 2 for testing
5. `stream_rob.py model.tflite odd 0.5 2` -> phone pipeline on held-out takes + talk; `evalfa.py` -> false wakes per hour

1.0.49 model (train_r all, rob weight 1): held-out complete takes caught ~16/17 at 0.5 (candidate
threshold; the on-device recognizer confirms on Android 13+), ~85% at 0.9 (model alone).
