#!/usr/bin/env bash
# Builds the Zoom Enhance desktop harness and runs it:
#   1. selftest: the denoise-pinned graph matches the original, tile plans, the halo limiter,
#      CPU fallback and the probe (fails the run on any error);
#   2. timing of zoom::enhance at the app's three detail budgets (Fast, Balanced, Max);
#   3. quality.py on every photo in photos/ (git-ignored; see README.md), before vs after.
#
# Needs cmake, a C++17 compiler, OpenCV 4 core + imgproc (libopencv-dev, or OpenCV_DIR pointing
# at a build), ONNX Runtime 1.32.0 (ORT_LIBRARY=/path/to/libonnxruntime.so.1.32.0, else the one
# in the onnxruntime Python package python3 imports), the headers from
# ./gradlew :app:unpackOnnxRuntime, and python3 with NumPy and Pillow (plus torch and lpips for
# the LPIPS column). ZOOM_PYTHON picks the interpreter (default python3).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
py="${ZOOM_PYTHON:-python3}"
if [[ -z "${ORT_LIBRARY:-}" ]]; then
    ORT_LIBRARY="$("$py" -c 'import glob, os, onnxruntime
print(sorted(glob.glob(os.path.join(os.path.dirname(onnxruntime.__file__), "capi", "libonnxruntime.so*")))[0])' 2> /dev/null || true)"
fi
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release -DORT_LIBRARY="$ORT_LIBRARY" \
    ${OpenCV_DIR:+-DOpenCV_DIR="$OpenCV_DIR"} ${ORT_INCLUDE_DIR:+-DORT_INCLUDE_DIR="$ORT_INCLUDE_DIR"} > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/out" "$here/photos"

"$here/build/zoom_enhance" selftest
echo
# Network input sizes of a 4:3 photo at the Fast, Balanced and Max budgets (0.25 / 0.5 / 1 MP).
for size in "577 433" "816 612" "1155 866"; do
    # shellcheck disable=SC2086
    "$here/build/zoom_enhance" time $size 2
done
echo
"$py" "$here/quality.py" "$here/build/zoom_enhance" "$here/photos" "$here/out"
