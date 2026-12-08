# Portrait host harness

Runs the app's Portrait pipeline (`app/src/main/cpp/PortraitEngine.cpp`, `PortraitSegNet.cpp`
and `PortraitDepthNet.cpp`, with the models from `app/src/main/assets/models/`) on a
desktop, so a change to the segmentation or blur can be checked on real photos without a
phone. It is not part of the Android build.

```
tools/portrait-harness/run.sh
```

needs `cmake`, a C++17 compiler, the OpenCV 4 development files (Debian/Ubuntu:
`libopencv-dev`) and ONNX Runtime 1.32.0, the version the app uses, for the depth network: its
library from the Python wheel (`pip install onnxruntime==1.32.0`; `run.sh` finds
`onnxruntime/capi/libonnxruntime.so.1.32.0` through `python3`, or set `ORT_LIBRARY` to it) and
the headers that `./gradlew :app:unpackOnnxRuntime` (part of every app build) unpacks into
`app/build/onnxruntime/headers`. It builds into `build/`, then:

1. runs two synthetic 12 MP scenes with a known subject mask and fails if the matte gets
   worse than the limits in `synthetic.cpp` (drawn figures, which the network does not
   take for a person: this checks the GrabCut fallback);
2. runs every JPEG in `photos/` and writes, per photo, to `out/`:
   - `<name>_sheet.jpg`: the input, the area kept sharp (red) with the head boxes (green),
     the depth network's relative depth (near = bright) and the result, side by side;
   - `<name>_result.jpg`: the blurred photo at full resolution;
   - `<name>_alpha.png`: the subject matte;
   - `<name>_preview.jpg`: the live viewfinder preview of that frame (the low-resolution
     blur overlay the app draws over the camera preview, here over the same small frame;
     without a face it keeps the subject found by distance sharp, as the app does);
3. writes each photo's mask kind and kept-sharp share to `out/summary.txt` and, if there is
   an `out/baseline.txt`, lists the photos whose share moved by 3 or more percentage points
   (`PORTRAIT_BASELINE_POINTS`) or whose mask kind changed. Save a run as the baseline with
   `cp out/summary.txt out/baseline.txt` before changing the pipeline, then look at the
   listed photos' sheets after the change.

`build/`, `out/` and `photos/` are git-ignored. Test photos are personal: keep them out of
the repository.

## Live blur and movement

The viewfinder's blur is always a moment behind the camera, so the app hides it while the
picture moves (`portrait::frameMotion`, thresholds in `PortraitFaceAnalyzer.kt`).
`build/portrait_motion` runs that measure over a sequence of frames, for instance the
viewfinder cut out of a screen recording:

```
ffmpeg -i recording.mp4 -vf "fps=30,crop=1080:1440:0:265,scale=480:640" frames/%04d.png
build/portrait_motion 30 frames/*.png
```

It prints the speed per frame (frame long sides per second), where the app would call the
picture moving, and a summary; `--start` and `--stop` try other thresholds. A screen recording
overstates the movement a little, because the app's own overlay and face brackets move in it.

Without a face, what the overlay keeps sharp is the subject from the depth network, which runs
only every second or so; slow movement under the thresholds adds up meanwhile (`PictureDrift.kt`).
`build/portrait_drift [noise sigma] [floor] [limit]` pans a synthetic scene at several speeds
and prints how long a subject stays trusted and how far the picture has moved by then, with and
without the drift limit (no photos or models needed).

## Test photos

Leave **Settings > Keep original portraits** on (the default), take Portrait photos, and copy the
`PORTRAIT_ORIGINAL_*.jpg` files from `DCIM/Camera` into `photos/` as files (messengers
recompress photos and strip their metadata).

The app stores what it used in each Portrait photo's EXIF user comment
(`PortraitSegmenter.captureNote`): the head boxes its face detector found and the blur
strength. The harness reads that note, so an original is processed here exactly as it was on
the phone. The blurred `PORTRAIT_*.jpg` carries the same note plus the processing time on the
phone and, as `live=`, how the viewfinder's live blur was keeping up before the shot
(milliseconds per overlay, between overlays, and behind the camera, then the percentage of
frames in which the picture moved and the blur was hidden); the harness reports both and skips
the file.

A photo without the note (another camera, an older version of the app) gets head boxes from
OpenCV's Haar face cascade instead, which is only close to what the phone would find. To set
them by hand, put the arguments in a file next to the photo, `<photo file name>.args`:

```
--eyes 1500,1260,240
```

(the point midway between the eyes and the distance between them, in pixels; repeat `--eyes`
for more people). `--faces l,t,r,b|l,t,r,b` gives normalized head boxes directly, `--no-faces`
runs without any, and `--strength 2` overrides the blur (1.0 is f/2.8, 2.0 is f/1.4).
`--no-model` skips the segmentation network, so GrabCut makes the mask as it does when the
network finds no person, and `--model file.onnx` tries another model with the same input
and output layout. `--no-depth` skips the depth network, so the blur is uniform, and
`--depth-model file.onnx` tries another one with the same input (`pixel_values`, any square
size a multiple of 14; it is run at 518 and, for the live preview, 266). `--focus x,y` (normalized)
acts as a held tap: without a face the subject is what is at that spot's distance (the app
records a held tap as `focus=` in the note, which the harness reads). Each photo's line says what made its mask
(`network`: the person network confirmed by a face; `network + depth` or `depth`: no face,
so the subject is what is at the distance in focus, with or without the network's guess
merged in; `GrabCut`) and whether the blur was graded by depth. Two more lines say how sure
the person network was of what it marked and, without a face, how much of the same area its
guess and the depth of field cover (under 50% the guess is dropped). With faces, a line says
when parts of the person mask far behind them (ceiling-fan blades) were dropped, and another
when the person network did not mark the face, so it was ignored and the photo treated as
faceless (a face the detector found on a dog or a shelf).

A photo without a face is the case to test with pets and things: `--no-faces` on a photo of
a person shows what happens when the phone's face detector misses the face.
Arguments given to `run.sh` apply to every photo.
