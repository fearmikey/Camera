# HDR fusion host harness

Times the app's HDR merge (`app/src/main/cpp/HdrFusion.cpp`: Mertens exposure fusion on
quarter-size frames for the base plus the two finest Laplacian levels at half and full size)
against OpenCV's full-size Mertens fusion (`cv::MergeMertens`, what the app ran before), on the
same aligned frames, and measures how far the two results differ. It is not part of the Android
build.

```
tools/hdr-harness/run.sh
```

needs `cmake`, a C++17 compiler, OpenCV 4 with the `photo` module (Debian/Ubuntu:
`libopencv-dev`, or `OpenCV_DIR=/path/to/lib/cmake/opencv4` for your own build; core, imgproc
and photo are enough) and `python3` with Pillow and NumPy. It builds into `build/`, then for
every bracket:

1. aligns the frames as the app does (`hdr::alignToMiddle`, timed once: it is the same before
   and after);
2. runs both fusions `HDR_REPS` times (default 3) on `HDR_THREADS` OpenCV threads (default 4,
   the app's `kOpenCvThreads`) and prints the median times;
3. prints the difference between the two results (mean and 99th percentile of the absolute
   difference out of 255, PSNR, mean luma of each) and writes `out/<name>_sheet.jpg`: a 1:1
   crop of the most different area, full Mertens | fast | difference x8.

Brackets: every sub-directory of the git-ignored `brackets/` with two or more JPEG frames (any
order, like the app's -2/0/+2 EV bracket); `HDR_SIZE=4000x3000` resizes them first (a 12 MP
phone frame). If `brackets/synthetic.jpg` exists, two synthetic 12 MP brackets are made from it
(`hdr.py synth`: about four stops more range than the photo, -2/0/+2 EV with small whole-pixel
hand shifts, once with sensor noise that is 4x stronger in the -2 EV frame and once clean).

`HDR_ONLY=mertens` or `HDR_ONLY=fast` in the environment makes `build/hdr_bench` run only one of
the two, to measure its peak memory.

Full Mertens weighs each pixel by its local contrast at full resolution, which also responds to
pixel noise; the fast fusion computes its weights at quarter size, where noise has averaged out.
So on noisy frames the two differ more than on clean ones (see the synthetic pair).
