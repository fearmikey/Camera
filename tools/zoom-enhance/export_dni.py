"""Builds app/src/main/assets/models/realesr_general_x4v3_dni.onnx.

Real-ESRGAN's two "general" x4v3 models (SRVGGNetCompact, BSD-3-Clause, by Xintao Wang et al.,
https://github.com/xinntao/Real-ESRGAN, release v0.2.5.0) share one architecture and differ
only in their weights:

  realesr-general-x4v3.pth      (strong denoise)
  realesr-general-wdn-x4v3.pth  (weak denoise: keeps more grain and fine texture)

Upstream's inference_realesrgan.py blends them with "deep network interpolation" (DNI):
every parameter = s * x4v3 + (1 - s) * wdn, with s = --denoise_strength in 0..1. This script
exports one ONNX graph that holds both weight sets as initializers and computes that blend
in the graph from a scalar input, so the app ships both models in one file and can choose the
denoise strength per photo without re-exporting or re-loading anything.

Graph: input "input" float32 [1, 3, H, W] RGB in 0..1; input "denoise" float32 [1] in 0..1;
output "output" float32 [1, 3, 4H, 4W] (not clamped). H and W are free.

Usage (Python 3 with torch, onnx, onnxruntime, numpy):
  curl -LO https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-x4v3.pth
  curl -LO https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-wdn-x4v3.pth
  python3 export_dni.py realesr-general-x4v3.pth realesr-general-wdn-x4v3.pth realesr_general_x4v3_dni.onnx
The checksums of both downloads and of the result are listed in the models' NOTICE.txt.
"""
import sys

import numpy as np
import onnx
import torch
import torch.nn as nn
import torch.nn.functional as F
from onnx import TensorProto, helper, numpy_helper


class SRVGGNetCompact(nn.Module):
    """Upstream's realesrgan/archs/srvgg_arch.py (num_feat 64, num_conv 32, upscale 4, PReLU)."""

    def __init__(self, num_in_ch=3, num_out_ch=3, num_feat=64, num_conv=32, upscale=4):
        super().__init__()
        self.upscale = upscale
        self.body = nn.ModuleList()
        self.body.append(nn.Conv2d(num_in_ch, num_feat, 3, 1, 1))
        self.body.append(nn.PReLU(num_parameters=num_feat))
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1))
            self.body.append(nn.PReLU(num_parameters=num_feat))
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)

    def forward(self, x):
        out = x
        for layer in self.body:
            out = layer(out)
        out = self.upsampler(out)
        return out + F.interpolate(x, scale_factor=self.upscale, mode="nearest")


def load(path):
    net = SRVGGNetCompact()
    net.load_state_dict(torch.load(path, map_location="cpu", weights_only=True)["params"], strict=True)
    return net.eval()


def main(strong_path, weak_path, out_path):
    import os
    import tempfile

    strong, weak = load(strong_path), load(weak_path)
    plain = os.path.join(tempfile.mkdtemp(), "plain.onnx")
    torch.onnx.export(
        strong, torch.rand(1, 3, 64, 64), plain, opset_version=17, dynamo=False,
        input_names=["input"], output_names=["output"],
        dynamic_axes={"input": {2: "height", 3: "width"}, "output": {2: "out_height", 3: "out_width"}},
        do_constant_folding=False,  # keep every parameter as its own initializer
    )
    model = onnx.load(plain)
    graph = model.graph
    weak_params = {k: v.detach().numpy() for k, v in weak.state_dict().items()}
    strong_params = {k: v.detach().numpy() for k, v in strong.state_dict().items()}

    # Map each exported initializer back to its parameter by value (the exporter may rename them).
    by_bytes = {v.astype(np.float32).tobytes(): k for k, v in strong_params.items()}
    graph.input.append(helper.make_tensor_value_info("denoise", TensorProto.FLOAT, [1]))
    one = numpy_helper.from_array(np.array([1.0], dtype=np.float32), "dni_one")
    graph.initializer.append(one)
    blend_nodes = [helper.make_node("Sub", ["dni_one", "denoise"], ["dni_weak_share"], name="dni_weak_share")]
    renamed = {}
    matched = 0
    for init in list(graph.initializer):
        if init.name == "dni_one":
            continue
        array = numpy_helper.to_array(init)
        key = by_bytes.get(array.astype(np.float32).tobytes())
        if key is None:
            continue
        matched += 1
        strong_name = init.name + "_strong"
        weak_name = init.name + "_weak"
        init.name = strong_name
        weak_array = weak_params[key].reshape(array.shape).astype(np.float32)
        graph.initializer.append(numpy_helper.from_array(weak_array, weak_name))
        blended = init.name[: -len("_strong")] + "_dni"
        # s * strong + (1 - s) * weak, broadcasting the [1] strength over the tensor.
        blend_nodes += [
            helper.make_node("Mul", [strong_name, "denoise"], [blended + "_a"], name=blended + "_a"),
            helper.make_node("Mul", [weak_name, "dni_weak_share"], [blended + "_b"], name=blended + "_b"),
            helper.make_node("Add", [blended + "_a", blended + "_b"], [blended], name=blended),
        ]
        renamed[strong_name[: -len("_strong")]] = blended
    if matched != len(strong_params):
        sys.exit(f"matched {matched} initializers, expected {len(strong_params)}")
    for node in graph.node:
        for i, name in enumerate(node.input):
            if name in renamed:
                node.input[i] = renamed[name]
    nodes = blend_nodes + list(graph.node)
    del graph.node[:]
    graph.node.extend(nodes)
    model.producer_name = "Camera export_dni.py"
    onnx.checker.check_model(model)
    onnx.save(model, out_path)

    # Check against upstream DNI (blended PyTorch weights) at a few strengths.
    import onnxruntime as ort

    session = ort.InferenceSession(out_path)
    x = torch.rand(1, 3, 40, 56)
    for s in (0.0, 0.35, 1.0):
        mixed = SRVGGNetCompact().eval()
        mixed.load_state_dict(
            {k: torch.from_numpy(s * strong_params[k] + (1 - s) * weak_params[k]) for k in strong_params}
        )
        with torch.no_grad():
            ref = mixed(x).numpy()
        got = session.run(None, {"input": x.numpy(), "denoise": np.array([s], dtype=np.float32)})[0]
        diff = float(np.abs(ref - got).max())
        print(f"denoise {s}: output {got.shape}, max abs diff vs PyTorch DNI {diff:.2e}")
        if diff > 1e-4:
            sys.exit("mismatch")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    main(*sys.argv[1:])
