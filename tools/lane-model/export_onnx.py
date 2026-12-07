# Export TwinLiteNet (MIT) to ONNX. Model code reviewed and copied to twinlite_model.py;
# weights loaded with weights_only=True (no pickled code runs).
import sys, os, torch
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from twinlite_model import TwinLiteNet
weights, out = sys.argv[1], sys.argv[2]
m = TwinLiteNet()
sd = torch.load(weights, map_location='cpu', weights_only=True)
sd = {k.replace('module.', '', 1): v for k, v in sd.items()}
m.load_state_dict(sd); m.eval()
print('params', sum(p.numel() for p in m.parameters()))
x = torch.zeros(1, 3, 360, 640)
torch.onnx.export(m, x, out, input_names=['image'], output_names=['drivable', 'lanes'], opset_version=17, dynamo=False)
print('ok')
