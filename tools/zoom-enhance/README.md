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

## Desktop harness (`harness/`)

`harness/run.sh` builds `ZoomEnhanceNet.cpp` and `OnnxPin.cpp` against a desktop OpenCV (core +
imgproc) and ONNX Runtime 1.32.0 (the Python wheel's library and the headers from
`./gradlew :app:unpackOnnxRuntime`; see the comments in `run.sh`) and runs:

1. `zoom_enhance selftest` (fails the run on any error): the graph with the denoise input fixed
   by `OnnxPin.cpp` gives the original graph's output at three strengths, tile plans, the halo
   limiter, the CPU fallback when the chosen backend is missing (a desktop has no NNAPI and the
   wheel no WebGPU) and the backend probe;
2. timing of `zoom::enhance` at the Fast, Balanced and Max input sizes;
3. `quality.py` on every photo in the git-ignored `harness/photos/` (one 768 x 576 crop at the
   center, or at the `x,y` fractions listed one per line in `<photo>.crops`): each crop is
   shrunk 4x with blur, noise at three levels and JPEG, upscaled, and scored against the
   original (luma PSNR, LPIPS when torch and the lpips package are installed, halo = how far the
   result leaves the truth's local range, tex = fine-detail energy against the truth) for the
   denoise the app picked before and the one it picks now. `harness/out/` gets one strip per
   crop: truth, bicubic, before, after.

`zoom_enhance backends` probes NNAPI, WebGPU and XNNPACK and runs a photo on each next to the
CPU's. On a desktop they are all missing (the fallback path); to check them on an Android
device or emulator, build the harness with the NDK against the AAR's library and OpenCV's prefab
library, push it with `libonnxruntime.so`, `libopencv_java4.so`, `libc++_shared.so` and the
model to `/data/local/tmp/zes/`, and run it there (`ZOOM_MODEL_FILE` sets the model path):

```sh
$NDK/bin/x86_64-linux-android31-clang++ -std=c++17 -O2 -Iapp/src/main/cpp -I<opencv aar>/prefab/modules/opencv_java4/include \
  -Iapp/build/onnxruntime/headers -DZOOM_MODEL_FILE='"/data/local/tmp/zes/realesr_general_x4v3_dni.onnx"' \
  tools/zoom-enhance/harness/main.cpp app/src/main/cpp/ZoomEnhanceNet.cpp app/src/main/cpp/OnnxPin.cpp \
  -L<opencv aar>/prefab/modules/opencv_java4/libs/android.x86_64 -lopencv_java4 \
  -Lapp/build/onnxruntime/jni/x86_64 -lonnxruntime -o zoom_enhance
adb shell 'cd /data/local/tmp/zes && LD_LIBRARY_PATH=. ./zoom_enhance backends'
```

Personal photos never go in the repository; public-domain ones (for example NPS photos on
Wikimedia Commons) are fine to keep locally in `harness/photos/`.

## Look and speed settings (measured with the harness)

Seven crops of four public-domain NPS photos (signs, lawn, shrubs, foliage), 4x simulated zoom:

| Input noise (ISO tier) | Before: denoise, no limiter | After: denoise + halo limiter |
|---|---|---|
| sigma 3 (<= 200) | 0.25: LPIPS 0.293, halo 0.60, tex 0.77 | 0.05: LPIPS 0.278, halo 0.32, tex 0.78 |
| sigma 6 (<= 800) | 0.50: LPIPS 0.307, halo 0.68, tex 0.74 | 0.25: LPIPS 0.288, halo 0.36, tex 0.77 |
| sigma 12 (> 800) | 0.85: LPIPS 0.370, halo 0.91, tex 0.63 | 0.50: LPIPS 0.307, halo 0.52, tex 0.73 |

The strong-denoise weights cause most of the painted look: LPIPS was best at denoise 0-0.1 for
clean input, 0.25 for moderate and 0.5 for heavy noise, and worse above 0.5 at every level, so
Auto now picks 0.05 / 0.25 / 0.5 by ISO and the manual levels are 0 / 0.25 / 0.5. The halo
limiter (`zoom::Finish`: each pixel stays within its 5 x 5 input neighborhood's range plus 35% of
that range) roughly halves the rims without changing LPIPS; a tighter limit (3 x 3, plus 2%)
cut more halo but grayed thin dark text, and mixing the bicubic upscale back into textured areas
lowered LPIPS, so neither ships.

Speed on the CPU: the session is built with the denoise value fixed (`OnnxPin.cpp`), so ONNX
Runtime folds the weight blend away, and tiles grew from 256 to 384 px (less work on the 16 px
context around each tile). A Max photo (1155 x 866 input) went from 17.6 s to 15.1 s on 4
threads of the build server (busy host; same run, alternating). On the emulator's x86 CPU the
fixed-denoise graph alone was 30% faster (9.0 s vs 13.1 s for a 160 px tile).

Hardware backends: the onnxruntime-android AAR carries NNAPI, WebGPU and XNNPACK (QNN is a
separate AAR, so not used). With the denoise input fixed, NNAPI accepts 73 of the graph's 74
nodes and WebGPU all of them (checked on the emulator with ONNX Runtime's node placement log);
XNNPACK takes only the convolutions (no PRelu), so its many CPU hand-offs made it slower than the
CPU there. The phone measures them itself (`ZoomEnhanceBackends`).
