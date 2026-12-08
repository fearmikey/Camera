# Zoom Enhance burst harness

Desktop check for Zoom Enhance's multi-frame super-resolution: it builds the app's own
`app/src/main/cpp/ZoomBurst.cpp` (with `NightMerge.cpp`) and `ZoomEnhanceNet.cpp` and runs the
app's upscaler model. Not part of the Android build.

`burst.py` makes the ground truth and the bursts. A sharp photo is the scene; every frame of a
simulated handheld burst sees it with a random shift of up to 3 sensor pixels and a roll of up
to 0.05 degrees, through a lens that is a little soft (Gaussian, 0.4 sensor pixel), sampled at
1/digital-zoom of the photo's size by box pixels behind an RGGB color filter, with sensor
noise (`day`: about 2 levels at mid-grey, `dim`: about 5), demosaiced (Malvar-He-Cutler) and
rounded to 8 bits. One frame is smeared by shake, one has a block that moved by 4 sensor pixels.
The camera streams the burst at the crop's own resolution (what the app asks for); the single
photo is frame 0 stretched to the photo size (bicubic), as the camera does today.

Compared against the truth, after registering each result to it to sub-pixel precision
(PSNR on RGB, SSIM on luma, 16 px border ignored):

| column | what |
|---|---|
| single | the stretched frame (today's photo) |
| burst | the merge (ZoomBurst.cpp) stretched to the photo size: the new photo without AI |
| single+sharp | frame 0 through the merge's own processing (8 copies of it): what the merge adds beyond its sharpening |
| single+AI | today's Zoom Enhance (network input at 1/zoom of the photo) |
| burst+AI x1 / x1.5 | the merge through Zoom Enhance with the network input at 1x / 1.5x the single photo's |

## Run

```sh
tools/zoom-burst-harness/run.sh                      # photos/*.jpg|png + a synthetic chart
tools/zoom-burst-harness/run.sh --zoom 4,6,8 --noise day,dim --size 1600x1200
```

Needs cmake, a C++17 compiler, OpenCV 4 core + imgproc (`libopencv-dev`, or `OpenCV_DIR`),
ONNX Runtime 1.32.0 (`pip install onnxruntime==1.32.0`, or `ORT_LIBRARY`) with the headers the
app's build unpacks (`./gradlew :app:unpackOnnxRuntime`, or `ORT_INCLUDE_DIR`), and python3
with Pillow and NumPy. Put sharp test photos (public-domain or your own; they are git-ignored
and never committed) in `photos/`. Timings use 4 OpenCV threads like the app
(`ZOOM_BURST_THREADS`); the network uses its own 4 (ZoomEnhanceNet.cpp).

`zoom_burst merge <out.ppm> <gridW> <gridH> <crop> <sharpen> <frame.ppm>...` and
`zoom_burst enhance <model.onnx> <in.ppm> <inW> <inH> <outW> <outH> <denoise> <out.ppm>` can
also be run on their own (P6 PPM in and out).
