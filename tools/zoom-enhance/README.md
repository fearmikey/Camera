# Zoom Enhance model

`export_dni.py` builds `app/src/main/assets/models/realesr_general_x4v3_dni.onnx`, the upscaler
behind Zoom Enhance (`app/src/main/cpp/ZoomEnhanceNet.cpp`), from the two official Real-ESRGAN
"general" x4v3 checkpoints (BSD-3-Clause, release v0.2.5.0 of
https://github.com/xinntao/Real-ESRGAN):

| File | SHA-256 |
|---|---|
| `realesr-general-x4v3.pth` (strong denoise) | `8dc7edb9ac80ccdc30c3a5dca6616509367f05fbc184ad95b731f05bece96292` |
| `realesr-general-wdn-x4v3.pth` (weak denoise) | `1641f8c4464b9f097c9fdda5589273713f67cf59f3d909e0bd688f0cee269dca` |

The graph holds both weight sets and blends them per run from a `denoise` input (0 = weak,
1 = strong), which is upstream's deep network interpolation (`--denoise_strength` in
`inference_realesrgan.py`). The script checks the result against PyTorch at three strengths.

```sh
python3 -m venv venv
venv/bin/pip install torch --index-url https://download.pytorch.org/whl/cpu
venv/bin/pip install onnx onnxruntime numpy
curl -LO https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-x4v3.pth
curl -LO https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-wdn-x4v3.pth
venv/bin/python export_dni.py realesr-general-x4v3.pth realesr-general-wdn-x4v3.pth realesr_general_x4v3_dni.onnx
sha256sum realesr_general_x4v3_dni.onnx
```

Built with torch 2.x (CPU) and onnx from PyPI; the export is deterministic (two runs gave the
same file). Its SHA-256 is listed in `app/src/main/assets/models/NOTICE.txt`. The weights are
float32 on purpose (ONNX Runtime's float16 path is much slower on phones).
