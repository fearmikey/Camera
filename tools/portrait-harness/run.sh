#!/usr/bin/env bash
# Builds the Portrait host harness and runs it:
#   1. two synthetic scenes, which fail the run if the matte regresses;
#   2. every JPEG in photos/ (see README.md), written to out/<name>_{result.jpg,alpha.png,sheet.jpg}.
# Extra arguments go to every photo run (e.g. ./run.sh --strength 2). A photo can have its own
# in a file next to it, <photo>.args (e.g. "--eyes 1500,1260,240" for a photo without the app's
# capture note).
#
# Needs cmake, a C++17 compiler and OpenCV 4 development files (Debian/Ubuntu: libopencv-dev).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/out" "$here/photos"

status=0
"$here/build/portrait_synthetic" "$here/out/synthetic" || status=1
"$here/build/portrait_synthetic" "$here/out/synthetic2" 1.0 seed2 || status=1

shopt -s nullglob nocaseglob
for photo in "$here"/photos/*.jpg "$here"/photos/*.jpeg; do
    name="$(basename "${photo%.*}")"
    args=()
    if [[ -f "$photo.args" ]]; then
        read -r -a args < "$photo.args" || true
    fi
    "$here/build/portrait_photo" "$photo" "$here/out/$name" ${args[@]+"${args[@]}"} "$@" || status=1
done
exit "$status"
