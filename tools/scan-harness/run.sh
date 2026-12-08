#!/usr/bin/env bash
# Builds the Scan mode host harness and runs its synthetic document photos (see synthetic.cpp):
# the run fails if the outline, the flattening or the looks regress. The pictures land in out/
# (PNG when python3 with Pillow is there, else PPM).
#
# Needs cmake, a C++17 compiler and OpenCV 4 with core and imgproc (Debian/Ubuntu: libopencv-dev,
# or OpenCV_DIR pointing at a build).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release ${OpenCV_DIR:+-DOpenCV_DIR="$OpenCV_DIR"} > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/out"

status=0
"$here/build/scan_synthetic" "$here/out/synthetic" || status=1

python3 - "$here/out" <<'EOF' 2> /dev/null || true
import glob, os, sys
from PIL import Image
for ppm in glob.glob(os.path.join(sys.argv[1], "*.ppm")):
    Image.open(ppm).save(ppm[:-4] + ".png")
    os.remove(ppm)
EOF
exit $status
