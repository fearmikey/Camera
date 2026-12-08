// Zoom Enhance: AI upscaling for photos taken at high digital zoom, like Pixel's Super Res
// Zoom. The network is Real-ESRGAN's general x4v3 (SRVGGNetCompact, BSD-3-Clause; see
// NOTICE.txt in app/src/main/assets/models), shipped as realesr_general_x4v3_dni.onnx: the
// strong-denoise and the weak-denoise ("wdn") weights in one graph, blended per run by a
// denoise strength (upstream's deep network interpolation; tools/zoom-enhance/export_dni.py
// builds the file). Run with ONNX Runtime (MIT) like Portrait's depth network.
//
// A photo zoomed past a lens holds less detail than its pixel count: the camera stretched a
// crop of the sensor to full size. enhance() shrinks it back to (at most) that detail, lets
// the network rebuild it 4x larger, cuts the rims the network draws past the input's local
// range (the halo limiter), and resizes the result to the photo's size.
//
// Speed: each session is built for one denoise value (OnnxPin.cpp turns that input into a
// constant, so ONNX Runtime folds the blend into plain weights), which lets ONNX Runtime's
// hardware execution providers in the onnxruntime-android AAR take the graph: NNAPI (the
// phone's NPU/GPU drivers) and WebGPU (the GPU, through Vulkan). Which one a phone uses is
// measured on the phone (probeBackend; chosen by ZoomEnhanceBackend.kt), and any failure falls
// back to the CPU for that photo.
//
// Like PortraitDepthNet.cpp this has no JNI/Android headers. All functions are thread-safe
// (one run at a time).
#pragma once

#include <opencv2/core.hpp>

#include <cstddef>

namespace zoom {

// Where the network runs. The values are persisted (ZoomEnhanceBackend.kt): never renumber.
enum class Backend : int {
    Cpu = 0,      // ONNX Runtime's CPU kernels; always available
    Xnnpack = 1,  // XNNPACK CPU kernels (its PRelu support is missing, so those stay on the CPU EP)
    Nnapi = 2,    // Android NNAPI (float16 allowed, its slow CPU reference device excluded)
    Gpu = 3,      // WebGPU (Vulkan on Android)
};
constexpr int kBackendCount = 4;

const char* backendName(Backend backend);

// Loads the ONNX model from memory (copied: sessions are rebuilt per denoise value and
// backend). Returns false, leaving any previously loaded model in place, when it cannot be
// loaded or is not the expected graph ("input" + "denoise" -> "output").
bool loadEnhanceModel(const char* data, size_t size);

bool enhanceModelLoaded();

// The backend enhance() tries first (default Cpu). One that fails during a photo is not tried
// again until the next setBackend call.
void setBackend(Backend backend);
Backend currentBackend();

struct Probe {
    bool ok = false;     // the backend built a session and ran it
    double ms = 0;       // its best time for the probe tile (after a warm-up run)
    double cpuMs = 0;    // the CPU's best time for the same tile
    float maxDiff = 0;   // largest difference from the CPU's output (0..1 scale)
    float meanDiff = 0;  // mean difference from the CPU's output
};

// Runs a fixed test pattern (one small tile) on [backend] and compares it with the CPU's run of
// the same tile (measured by the first probe after loading, then reused). The model must be
// loaded.
Probe probeBackend(Backend backend);

// The halo limiter: GAN upscalers overshoot at edges (the dark rims around the mailbox
// numerals). Each output pixel is kept within the input's local range (window x window input
// pixels around it) widened by contrast x that range + floor (0..1 scale), so a thin stroke
// may still get darker than its blurred input but rims far past anything nearby are cut.
// Tuned on simulated zoom crops (tools/zoom-enhance/README.md): halos -40%, LPIPS unchanged.
struct Finish {
    float contrast = 0.35f;
    int window = 5;
    float floor = 0.01f;
    bool enabled = true;
};

struct Stats {
    int tiles = 0;
    double networkMs = 0;
    double totalMs = 0;
    Backend backend = Backend::Cpu;  // where the photo was actually upscaled
    bool fellBack = false;           // the chosen backend failed and the CPU redid the photo
};

// Upscales [rgba] (CV_8UC4) into [dst] (CV_8UC4, already sized: normally the photo's own
// size): [rgba] is first resized to [input] (the network's input; at least 8 x 8), the
// network makes it 4x larger, the halo limiter runs, and that is resized to [dst]'s size.
// [denoise] is 0 (the weak-denoise weights: keeps grain and fine texture) to 1 (the
// strong-denoise weights: smoother). False, with [dst] possibly half written, when no model is
// loaded or a step fails on the CPU too.
bool enhance(const cv::Mat& rgba, cv::Size input, float denoise, cv::Mat& dst, Stats* stats = nullptr);
bool enhance(const cv::Mat& rgba, cv::Size input, float denoise, const Finish& finish, cv::Mat& dst,
             Stats* stats = nullptr);

// --- Pure helpers, exposed for the desktop harness ---

// How a width x height input is cut into tiles of at most maxTile pixels a side. Even: the
// fewest tiles, sized to split the image evenly (CPU: any input shape is fine). Fixed: every
// tile exactly maxTile (hardware backends compile for one shape; an image side shorter than
// that is padded). The last tile of a row or column is moved back to end at the edge.
struct TileGrid {
    int tileW = 0, tileH = 0;  // input pixels per tile (what is kept of each run)
    int tilesX = 0, tilesY = 0;
    int width = 0, height = 0;  // the area the tiles cover: the image, or more when padded
    int x(int i) const;
    int y(int j) const;
};
TileGrid planTiles(int width, int height, int maxTile, bool fixed);

// Applies the halo limiter to one 4x output tile [out] (CV_32FC3, 0..1), made from the input
// pixels [guide] (CV_32FC3, 0..1: the tile's input area plus kGuideBorder pixels of context
// on every side).
void limitHalos(const cv::Mat& guide, const Finish& finish, cv::Mat& out);
constexpr int kGuideBorder = 3;

}  // namespace zoom
