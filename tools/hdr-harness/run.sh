#!/usr/bin/env bash
# Builds the HDR host harness and runs it on every bracket in brackets/ (one sub-directory per
# bracket, its JPEG frames in any order; see README.md) plus two synthetic 12 MP brackets (with
# and without sensor noise) made from brackets/synthetic.jpg when that photo exists. For each one it prints the time of OpenCV's full
# Mertens fusion (the app's previous merge) and of HdrFusion.cpp's fast fusion, and the
# difference between their results; out/<name>_sheet.jpg shows a 1:1 crop of both.
#
# Needs cmake, a C++17 compiler, OpenCV 4 with the photo module (Debian/Ubuntu: libopencv-dev, or
# OpenCV_DIR pointing at a build), python3 with Pillow and NumPy.
#   HDR_THREADS (default 4, the app's kOpenCvThreads), HDR_REPS (default 3), HDR_SIZE (default
#   keep: frames at their own size; e.g. 4000x3000 for a 12 MP phone frame).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
threads="${HDR_THREADS:-4}"
reps="${HDR_REPS:-3}"
size="${HDR_SIZE:-keep}"
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release ${OpenCV_DIR:+-DOpenCV_DIR="$OpenCV_DIR"} > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/out" "$here/brackets"

run() {  # <name> <ppm dir>
    local name="$1" dir="$2"
    echo "== $name"
    "$here/build/hdr_bench" "$threads" "$reps" "$here/out/$name" "$dir"/frame*.ppm
    python3 "$here/hdr.py" compare "$here/out/${name}_mertens.ppm" "$here/out/${name}_fast.ppm" "$here/out/${name}_sheet.jpg"
}

shopt -s nullglob nocaseglob
for dir in "$here"/brackets/*/; do
    name="$(basename "$dir")"
    frames=("$dir"*.jpg "$dir"*.jpeg)
    (( ${#frames[@]} >= 2 )) || continue
    python3 "$here/hdr.py" ppm "$here/build/frames/$name" "$size" "${frames[@]}" > /dev/null
    run "$name" "$here/build/frames/$name"
done
if [[ -f "$here/brackets/synthetic.jpg" ]]; then
    # With sensor noise (the -2 EV frame 4x noisier) and without.
    for noise in 0.002 0; do
        name="synthetic-noise$noise"
        python3 "$here/hdr.py" synth "$here/build/frames/$name" "${HDR_SYNTH_SIZE:-4000x3000}" \
            "$here/brackets/synthetic.jpg" "$noise" > /dev/null
        run "$name" "$here/build/frames/$name"
    done
fi
