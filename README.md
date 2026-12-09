# Aspicio Camera

A free and open-source Android camera app with computational photography that runs entirely on-device. No Google Play Services, no proprietary libraries, no analytics and no network access.

## Download

Aspicio Camera needs Android 12 (API 31) or higher.

- **GitHub**: download an APK from the [latest release](https://github.com/fearmikey/Aspicio-Camera/releases/latest). Each release has one APK per processor type (ABI). Pick the one that matches your phone:

  | File | For |
  |---|---|
  | `Camera-<version>-arm64-v8a.apk` | Almost every phone from the last several years. Pick this one if you're not sure. |
  | `Camera-<version>-armeabi-v7a.apk` | Older 32-bit phones. |
  | `Camera-<version>-x86_64.apk` | 64-bit Intel/AMD devices, such as emulators and some Chromebooks. |
  | `Camera-<version>-x86.apk` | 32-bit Intel/AMD devices and emulators. |

  The APKs are split by ABI because the native libraries (OpenCV, ONNX Runtime) would make a universal APK several times larger. If you're unsure which one your phone needs, an app such as [CPU Info](https://f-droid.org/packages/com.kgurgul.cpuinfo/) or `adb shell getprop ro.product.cpu.abi` shows it.
- **F-Droid**: the app has been submitted to F-Droid ([inclusion request](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/58968)) but isn't available there yet. Once it is, F-Droid installs the right APK for your phone automatically and keeps it updated. F-Droid will publish the same signed APKs as the GitHub releases, so you can switch between the two without reinstalling.

## Features

- **Photo**: GPU pixel binning for clean ~12 MP shots, or full sensor resolution.
- **Night**: long-exposure metering and a test frame that raises the exposure where auto-exposure has run out (a dark room), then a burst of 6–12 manual exposures taking about 3 seconds (up to 1/8 s each with OIS, 1/15 s without, and up to 1/3 s in the dark) merged with the sharpest of the first frames as the reference: shaken frames are left out, the rest are aligned to sub-pixel precision and merged region by region (an area that moved keeps the reference's content instead of a ghost), then brightened by up to 5 EV in linear light to a bright, contrasty night-mode look (measured black point, highlights rolled off in their own color, contrast curve), cleaned of chroma noise, sharpened and dithered from a 16-bit merge (no banding). The viewfinder stays live during the capture with a "Hold still" prompt, an aim guide, a countdown that starts with the shutter press and fills a ring around the stop button, which finishes early with the frames taken so far. **Auto Night** (flash setting) uses it automatically for Photo-mode shots in the dark.
- **HDR** (photo option): deterministic -2/0/+2 EV manual exposure bracket, aligned and merged with fast Mertens exposure fusion (a quarter-size base with full-size detail).
- **Long exposure**: handheld, ~2 s of back-to-back base-ISO frames (16–32) aligned and averaged in linear light for silky water, with bright light trails recovered from clipped highlights.
- **Time lapse**: speeds up 15x (one frame every half second, played at 30 fps).
- **Portrait**: starts at a flattering 2x on the rear camera (1x/2x, pinch 1–3x) and at the full selfie view on the front (.7x/1x), a live preview of the background blur in the viewfinder with face brackets and framing hints, face-priority focus/exposure, and an adjustable blur (ƒ/1.4–ƒ/16). The shutter is free again right after a shot while the photo is finished in the background. A small on-device person-segmentation network (PP-HumanSeg, run with OpenCV) finds the people, with a face-seeded OpenCV GrabCut segmentation as the fallback; a guided filter snaps the cut-out to hair and edges, and the background gets a lens-style disc blur with glowing highlights and matched grain, graded by distance with an on-device depth estimate (Depth Anything V2 Small, run with ONNX Runtime): things near the subject are blurred less than things far behind. Pets and things work too: without a face, the depth estimate picks out the subject (tap and hold to choose it), and the viewfinder previews which one. Keeps the unblurred original too (can be turned off in Settings).
- **Zoom Enhance** (optional, Photo settings): photos zoomed in 2x or more past a lens (e.g. 4x on the main camera; 2x a high-resolution telephoto, such as 10x on a 48 MP 5x one, counts as a lens) also get an AI-upscaled copy, made on the phone in the background like Pixel's Super Res Zoom. The photo is shrunk to the detail the stretched sensor crop really holds and rebuilt 4x larger by Real-ESRGAN (general x4v3, run with ONNX Runtime), in tiles. Far past a lens it first takes a short burst and merges it on a finer grid (multi-frame super-resolution), so even the saved photo holds more real detail. It runs on the phone's GPU or NPU when that gives the same picture faster than the CPU (checked on the first enhanced photo), with a halo limiter against dark rims. The amount of detail it works on is picked from the phone's memory, cores and performance class, and the noise reduction from the light (both can be set by hand). The original is always kept.
- **Astro**: a tripod interval shooter for star trails: manual exposures up to the sensor's longest shutter speed, focus locked at infinity, Kelvin white balance from the sensor's calibration, 1–1000 frames with an optional gap, optional RAW + JPEG, saved to `DCIM/Astro` behind a dim red session screen.
- **Scan**: documents with a live page outline, perspective correction (corner editor with a magnifier) and four looks: Auto (shadows and tint removed), Grayscale, B&W and Original.
- **Panorama**: tap and sweep; image-tracked cylindrical capture with a live 360° preview strip and level guide, auto-stop at a full circle, and a native C++ stitcher (focal self-calibration, pairwise refinement, drift leveling, gain matching, min-cost seams, multi-band blending).
- **Video** with audio, pause/resume and snapshots. **QuickTake**: long-press the shutter in Photo mode.
- **Slow motion** on devices with constrained high-speed capture: 1/4x (120 fps) or 1/8x (240 fps) where supported, with a live viewfinder while recording; files play back in slow motion in any player.
- **Manual controls**: a tool row with exposure compensation, ISO and shutter (logarithmic dials), manual focus and white-balance presets; each tool opens a sliding tick dial above the shutter. Applied live without restarting the camera; shutter speeds slower than 1/30 s keep the viewfinder smooth and show their brightness, and only the photo uses the long exposure.
- **Tap to focus**: tap the viewfinder to focus and expose for that spot; a small marker shows the focus is held until you turn the camera away. If nothing sharp is found, the spot is still used for exposure and autofocus carries on.
- **AE/AF lock**: long-press the viewfinder to lock focus and exposure, then recompose. Tap the "AE/AF lock" label or anywhere else to release it.
- **Brightness slider**: tap to focus, then drag the sun icon up or down.
- **Video options**: 1080p or 4K, stabilization, torch.
- **Macro focus** mode.
- **RAW + JPEG** (DNG) capture.
- **Palm timer**: hold up an open hand next to your face to start a 3-second countdown (no ML models).
- Lens switching for ultra wide and telephoto lenses that some phones (some Xiaomi, Poco, Motorola, older Samsung) list outside the default camera, including video on them.
- Zoom buttons that match the phone's actual lenses and end at twice the longest one (e.g. .5 / 1x / 2x / 5x / 10x), with smooth glides between them. Pinch goes further: Photo zooms past the camera's own limit up to 100x (a 30x camera reaches 100x, a 10x camera 33x) by cropping the viewfinder and the photo; Zoom Enhance then works on that crop.
- Grid overlays (3×3, 4×4, golden ratio), horizon leveler (landscape) and top-down leveler, pinch to zoom with live zoom readout, double-tap to switch camera, volume-key shutter, one-tap flash Auto Night / Auto flash / On / Off.
- Controls rotate with the device in landscape.
- **Code scanner** (on-device): QR codes and EAN/UPC barcodes, several at once, outlined live in the viewfinder. Smart actions join Wi-Fi, add contacts or calendar events, write email/SMS, dial or open maps. Can also scan a code from an image.
- Low-light prompt to switch to Night (unless Auto Night is on, which handles it automatically).
- Volume keys as shutter, zoom or volume; video frame rate (30/60 fps) and audio toggle.
- Optional geotagging through the framework `LocationManager`.
- Works as the lock-screen camera.
- **First-launch setup**: asks for the permissions (only the camera is required; microphone and location are optional), shows which camera the power button's double press opens, unlocked and from the lock screen, and brings up Android's own "Open with" dialog to make it this one, then tests the phone: Zoom Enhance is only offered where its AI upscaler runs and is fast enough. Can be run again from Settings.

## Architecture

Compose UI -> `CameraViewModel` (StateFlow) -> `HybridCaptureEngine`, which routes to:
- `CameraXProvider`: preview, standard/binned/portrait photos, video, panorama, palm-timer analysis.
- `Camera2Provider`: Night, HDR, RAW and slow motion. CameraX is released for these and restored afterwards.

Native code (`app/src/main/cpp`) uses OpenCV from the official Maven Central AAR via prefab, and ONNX Runtime from its official Maven Central AAR (unpacked by the Gradle build, which has no prefab module for it). The models (`app/src/main/assets/models/`, see `NOTICE.txt` there): Portrait's segmentation is run by OpenCV's DNN module, its depth estimate and Zoom Enhance's upscaler by ONNX Runtime. `tools/zoom-enhance` rebuilds the upscaler's ONNX file from the official Real-ESRGAN weights.

`tools/portrait-harness` runs the Portrait pipeline on a desktop, on synthetic scenes and on your own test photos (see its README).

## Support

Aspicio Camera is free, has no ads and never will. If you enjoy it, you can support development at [buymeacoffee.com/ximw7nxi1j](https://buymeacoffee.com/ximw7nxi1j). Bug reports and feature requests are welcome in the [issue tracker](https://github.com/fearmikey/Aspicio-Camera/issues), and pull requests too: see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Copyright (C) 2026 the Aspicio Camera contributors.

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. See [LICENSE](LICENSE).

## Dependencies & licenses

All runtime dependencies are free software:

| Dependency | License |
|---|---|
| AndroidX (Compose, CameraX, DataStore, Lifecycle) | Apache-2.0 |
| OpenCV 4.12 (`org.opencv:opencv`, Maven Central) | Apache-2.0 |
| ONNX Runtime 1.32 (`com.microsoft.onnxruntime:onnxruntime-android`, Maven Central; native library only) | MIT |
| Kotlin stdlib / coroutines | Apache-2.0 |
| PP-HumanSeg person-segmentation model (`human_segmentation_pphumanseg_2023mar.onnx` from the [OpenCV Zoo](https://github.com/opencv/opencv_zoo/tree/main/models/human_segmentation_pphumanseg), ported from PaddleHub) | Apache-2.0 |
| Depth Anything V2 Small depth model ([DepthAnything/Depth-Anything-V2](https://github.com/DepthAnything/Depth-Anything-V2), the ONNX export from [onnx-community](https://huggingface.co/onnx-community/depth-anything-v2-small) unchanged, shipped as `depth_anything_v2_small.onnx`) | Apache-2.0 |
| Real-ESRGAN general x4v3 upscaler ([xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN), both official checkpoints of release v0.2.5.0, strong and weak denoise, in one ONNX file built by `tools/zoom-enhance/export_dni.py`, shipped as `realesr_general_x4v3_dni.onnx`) | BSD-3-Clause |

## Building

1. Open in Android Studio (Ladybug or newer) with the NDK and CMake 3.22.1 installed.
2. Build and deploy to a device running Android 12 (API 31) or higher.

The universal APK includes all four ABIs (OpenCV makes it large). To build a single-ABI APK with its own version code (`base * 10 + n`):

```
./gradlew assembleRelease -PabiFilter=arm64-v8a   # n: armeabi-v7a=1, arm64-v8a=2, x86=3, x86_64=4
```

Store listing metadata for F-Droid lives in `fastlane/metadata/android/`.

### Releases (reproducible builds)

F-Droid builds each release tag from source and publishes it with the developer's signature only if its APK is byte-identical to the signed one on the GitHub release. To build those APKs, tag the release, then run:

```
scripts/build-release.sh v1.2.4 /path/to/Camera-Release.jks
```

The script clones the tag fresh and builds each ABI clean (the way F-Droid does), signs the APKs, and writes `dist/<tag>/Camera-<versionName>-<abi>.apk` (e.g. `Camera-1.2.4-arm64-v8a.apk`; most phones want `arm64-v8a`). Upload all four to the GitHub release for that tag.
