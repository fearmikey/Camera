#!/usr/bin/env bash
# Builds the Portrait host harness and runs it:
#   1. two synthetic scenes, which fail the run if the matte regresses;
#   2. every JPEG in photos/ (see README.md), written to out/<name>_{result.jpg,alpha.png,sheet.jpg}.
# Extra arguments go to every photo run (e.g. ./run.sh --strength 2). A photo can have its own
# in a file next to it, <photo>.args (e.g. "--eyes 1500,1260,240" for a photo without the app's
# capture note).
#
# Each photo's mask kind and kept-sharp share go to out/summary.txt. If out/baseline.txt exists
# (a summary saved earlier: cp out/summary.txt out/baseline.txt), the photos whose share moved
# by at least PORTRAIT_BASELINE_POINTS (default 3) percentage points, or whose mask kind changed,
# are listed at the end, so a change to the pipeline shows which photos to look at.
#
# Needs cmake, a C++17 compiler, OpenCV 4 development files (Debian/Ubuntu: libopencv-dev) and
# ONNX Runtime 1.32.0 (see README.md): ORT_LIBRARY=/path/to/libonnxruntime.so.1.32.0, else the
# one in the onnxruntime Python package that python3 imports (pip install onnxruntime==1.32.0).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
if [[ -z "${ORT_LIBRARY:-}" ]]; then
    ORT_LIBRARY="$(python3 -c 'import glob, os, onnxruntime
print(sorted(glob.glob(os.path.join(os.path.dirname(onnxruntime.__file__), "capi", "libonnxruntime.so*")))[0])' 2> /dev/null || true)"
fi
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release -DORT_LIBRARY="$ORT_LIBRARY" > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/out" "$here/photos"

status=0
"$here/build/portrait_synthetic" "$here/out/synthetic" || status=1
"$here/build/portrait_synthetic" "$here/out/synthetic2" 1.0 seed2 || status=1

summary="$here/out/summary.txt"
: > "$summary"
shopt -s nullglob nocaseglob
for photo in "$here"/photos/*.jpg "$here"/photos/*.jpeg; do
    name="$(basename "${photo%.*}")"
    args=()
    if [[ -f "$photo.args" ]]; then
        read -r -a args < "$photo.args" || true
    fi
    log="$("$here/build/portrait_photo" "$photo" "$here/out/$name" ${args[@]+"${args[@]}"} "$@")" || status=1
    printf '%s\n' "$log"
    # "<name>.jpg: WxH, N face(s) from X, <kind> mask, ... NN% kept sharp" -> "<name>|<kind>|NN"
    printf '%s\n' "$log" | sed -nE "s/^[^:]+: [0-9]+x[0-9]+, .*, ([a-zA-Z +]+) mask, .* ([0-9]+)% kept sharp$/$name|\\1|\\2/p" \
        >> "$summary" || true
done

baseline="$here/out/baseline.txt"
if [[ -f "$baseline" && -s "$summary" ]]; then
    points="${PORTRAIT_BASELINE_POINTS:-3}"
    echo
    echo "Changes against out/baseline.txt (kept sharp moved by >= $points points, or another mask kind):"
    awk -F'|' -v points="$points" '
        NR == FNR { kind[$1] = $2; share[$1] = $3; next }
        ($1 in share) {
            d = $3 - share[$1]
            if (d < 0) d = -d
            if (d >= points || $2 != kind[$1]) {
                printf "  %s: %s %s%% -> %s %s%%\n", $1, kind[$1], share[$1], $2, $3
                changed++
            }
        }
        END { if (!changed) print "  none" }
    ' "$baseline" "$summary"
fi
exit "$status"
