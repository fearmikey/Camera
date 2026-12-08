// Zoom Enhance: AI upscaling for photos taken at high digital zoom. See ZoomEnhanceNet.hpp.

#include "ZoomEnhanceNet.hpp"

#include "OnnxPin.hpp"

#include <onnxruntime_cxx_api.h>
#if defined(__ANDROID__)
#include <nnapi_provider_factory.h>
#endif
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <exception>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

namespace zoom {
namespace {

// The network upscales 4x.
constexpr int kScale = 4;
// The image is cut into tiles (planTiles), each run with kPad pixels of its neighbors (or of
// the mirrored image edge) around it; only the middle of each result is kept, so tiles meet
// without visible seams (measured on a desktop: 0.26 mean absolute difference from a
// whole-image run inside the frame, about 1 within 8 px of a seam).
constexpr int kPad = 16;
// CPU: tiles of at most 384 px, split evenly. Bigger tiles waste less work on the kPad
// context (desktop, 4 threads: 14.4 s per input megapixel at 384 vs 16.5 s at 256) for about
// 45 MB per 64-channel activation instead of 21 MB.
constexpr int kCpuMaxTile = 384;
// Hardware backends compile the graph for one input shape, so their tiles are all exactly
// this size (the session is reused across photos).
constexpr int kFixedTile = 256;
// probeBackend's test tile: small, so probing every backend on a phone's CPU stays around a
// second each.
constexpr int kProbeTile = 128;

// Like PortraitDepthNet.cpp (measured on a Pixel 10 Pro XL: 4 threads beat 6 and 8 there).
constexpr int kThreads = 4;

// Sessions are built per denoise value, rounded to this step.
constexpr float kDenoiseStep = 0.01f;

struct SessionKey {
    Backend backend = Backend::Cpu;
    int denoise = -1;  // in kDenoiseStep units
    int runW = 0;      // 0: dynamic input shape
    int runH = 0;
    bool operator==(const SessionKey& o) const {
        return backend == o.backend && denoise == o.denoise && runW == o.runW && runH == o.runH;
    }
};

struct EnhanceNet {
    std::mutex mutex;
    std::vector<char> model;  // the original ONNX bytes
    bool loaded = false;
    Backend backend = Backend::Cpu;
    bool broken[kBackendCount] = {};
    // The most recently used session (one photo's settings are usually the next one's too).
    std::unique_ptr<Ort::Session> session;
    SessionKey key;
    // probeBackend's CPU reference (the same for every backend probed): output and best time.
    std::vector<float> probeReference;
    double probeCpuMs = 0;
};

// Never destroyed, like the environment below: at process exit a static session would be torn
// down after the environment and the GPU backend's own statics (seen on the emulator: WebGPU
// aborted on a destroyed mutex at exit).
EnhanceNet& net() {
    static EnhanceNet* instance = new EnhanceNet();
    return *instance;
}

Ort::Env& ortEnv() {
    // ONNX Runtime keeps one environment per process; this shares the depth network's.
    static Ort::Env* env = new Ort::Env(ORT_LOGGING_LEVEL_WARNING, "zoom-enhance");
    return *env;
}

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

int quantize(float denoise) {
    return static_cast<int>(std::lround(std::clamp(denoise, 0.f, 1.f) / kDenoiseStep));
}

void appendBackend(Ort::SessionOptions& options, Backend backend) {
    switch (backend) {
        case Backend::Cpu:
            return;
        case Backend::Xnnpack:
            // XNNPACK runs its own thread pool; ONNX Runtime's would only add contention.
            options.SetIntraOpNumThreads(1);
            options.AppendExecutionProvider("XNNPACK", {{"intra_op_num_threads", std::to_string(kThreads)}});
            return;
        case Backend::Nnapi:
#if defined(__ANDROID__)
            // float16 is precise enough for an 8-bit photo (probeBackend checks); without
            // CPU_DISABLED, NNAPI may pick its reference CPU device, far slower than ours.
            Ort::ThrowOnError(OrtSessionOptionsAppendExecutionProvider_Nnapi(
                    options, NNAPI_FLAG_USE_FP16 | NNAPI_FLAG_CPU_DISABLED));
            return;
#else
            throw std::runtime_error("NNAPI exists only on Android");
#endif
        case Backend::Gpu:
            options.AppendExecutionProvider("WebGPU", {});
            return;
    }
    throw std::runtime_error("unknown backend");
}

// A session of the model with [denoise] fixed, on [backend], for runW x runH inputs (0 x 0:
// any size). Throws on failure.
std::unique_ptr<Ort::Session> makeSession(const std::vector<char>& model, Backend backend, int denoise, int runW,
                                          int runH) {
    const std::string pinned =
            onnxpin::pinScalarInput(model.data(), model.size(), "denoise", static_cast<float>(denoise) * kDenoiseStep);
    if (pinned.empty()) throw std::runtime_error("cannot fix the denoise input");
    Ort::SessionOptions options;
    options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
    options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
    options.SetIntraOpNumThreads(kThreads);
    options.SetInterOpNumThreads(1);
    // Runs in the background beside the live camera: sleep between runs instead of spinning.
    options.AddConfigEntry("session.intra_op.allow_spinning", "0");
    if (runW > 0 && runH > 0) {
        options.AddFreeDimensionOverrideByName("height", runH);
        options.AddFreeDimensionOverrideByName("width", runW);
    }
    appendBackend(options, backend);
    return std::make_unique<Ort::Session>(ortEnv(), pinned.data(), pinned.size(), options);
}

// The cached session for [key], built if needed. Caller holds net().mutex.
Ort::Session& sessionFor(const SessionKey& key) {
    if (!net().session || !(net().key == key)) {
        net().session.reset();  // free the old one first: two sessions' arenas at once cost memory
        net().session = makeSession(net().model, key.backend, key.denoise, key.runW, key.runH);
        net().key = key;
    }
    return *net().session;
}

// One run of [session] on [blob] (1 x 3 x runH x runW planes); the 1 x 3 x 4runH x 4runW
// result. Throws on failure.
Ort::Value runOnce(Ort::Session& session, std::vector<float>& blob, int runW, int runH) {
    const int64_t shape[4] = {1, 3, runH, runW};
    const Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
    Ort::Value input = Ort::Value::CreateTensor<float>(memory, blob.data(), blob.size(), shape, 4);
    const char* inputNames[] = {"input"};
    const char* outputNames[] = {"output"};
    std::vector<Ort::Value> outputs = session.Run(Ort::RunOptions{nullptr}, inputNames, &input, 1, outputNames, 1);
    if (outputs.empty() || !outputs[0].IsTensor()) throw std::runtime_error("no output");
    const Ort::TensorTypeAndShapeInfo info = outputs[0].GetTensorTypeAndShapeInfo();
    if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT ||
        info.GetElementCount() != static_cast<size_t>(3) * runW * kScale * runH * kScale) {
        throw std::runtime_error("unexpected output");
    }
    return std::move(outputs[0]);
}

// Step 2 of enhance: [rgb] (CV_32FC3, 0..1, the network input size) to [big] (CV_8UC3, 4x),
// tile by tile on [backend]. Throws on failure. Caller holds net().mutex.
int upscale(const cv::Mat& rgb, Backend backend, int denoise, const Finish& finish, cv::Mat& big) {
    const bool fixed = backend != Backend::Cpu;
    const TileGrid grid = planTiles(rgb.cols, rgb.rows, fixed ? kFixedTile : kCpuMaxTile, fixed);
    const int runW = grid.tileW + 2 * kPad;
    const int runH = grid.tileH + 2 * kPad;
    Ort::Session& session =
            sessionFor(SessionKey{backend, denoise, fixed ? runW : 0, fixed ? runH : 0});
    // kPad of mirrored edge all around for the outer tiles' context, plus whatever a fixed
    // tile needs past a short image side (cropped off again below).
    cv::Mat padded;
    cv::copyMakeBorder(rgb, padded, kPad, kPad + grid.height - rgb.rows, kPad, kPad + grid.width - rgb.cols,
                       cv::BORDER_REFLECT_101);
    cv::Mat full(grid.height * kScale, grid.width * kScale, CV_8UC3);

    const int outW = runW * kScale;
    const int outH = runH * kScale;
    const size_t plane = static_cast<size_t>(outW) * outH;
    const cv::Rect keep(kPad * kScale, kPad * kScale, grid.tileW * kScale, grid.tileH * kScale);
    // The network's input, 1 x 3 x runH x runW (channel planes), filled per tile.
    const size_t inPlane = static_cast<size_t>(runW) * runH;
    std::vector<float> blob(3 * inPlane);
    std::vector<cv::Mat> inPlanes;
    for (int c = 0; c < 3; ++c) inPlanes.emplace_back(runH, runW, CV_32F, blob.data() + c * inPlane);
    std::vector<cv::Mat> channels(3);
    for (int ty = 0; ty < grid.tilesY; ++ty) {
        const int y = grid.y(ty);
        for (int tx = 0; tx < grid.tilesX; ++tx) {
            const int x = grid.x(tx);
            const cv::Mat tile = padded(cv::Rect(x, y, runW, runH));
            cv::split(tile, inPlanes);  // into blob
            Ort::Value output = runOnce(session, blob, runW, runH);
            const float* out = output.GetTensorData<float>();
            for (int c = 0; c < 3; ++c) {
                channels[c] = cv::Mat(outH, outW, CV_32F, const_cast<float*>(out + c * plane))(keep);
            }
            cv::Mat merged;
            cv::merge(channels, merged);
            if (finish.enabled) {
                limitHalos(tile(cv::Rect(kPad - kGuideBorder, kPad - kGuideBorder, grid.tileW + 2 * kGuideBorder,
                                         grid.tileH + 2 * kGuideBorder)),
                           finish, merged);
            }
            // 0..1 (the network overshoots a little at edges) to 8 bits; convertTo saturates.
            merged.convertTo(full(cv::Rect(x * kScale, y * kScale, grid.tileW * kScale, grid.tileH * kScale)),
                             CV_8UC3, 255.0);
        }
    }
    big = full(cv::Rect(0, 0, rgb.cols * kScale, rgb.rows * kScale));
    return grid.tilesX * grid.tilesY;
}

// probeBackend's input: edges, gradients and noise, the same on every run.
cv::Mat probePattern(int side) {
    cv::Mat m(side, side, CV_32FC3);
    uint32_t seed = 12345;
    for (int y = 0; y < side; ++y) {
        for (int x = 0; x < side; ++x) {
            seed = seed * 1664525u + 1013904223u;
            const float noise = static_cast<float>(seed >> 8) / 16777216.f - 0.5f;
            const float edge = ((x / 16 + y / 24) % 2) ? 0.8f : 0.2f;
            const float wave = 0.5f + 0.5f * std::sin(0.15f * x + 0.05f * y * y / side);
            m.at<cv::Vec3f>(y, x) = cv::Vec3f(edge, wave, std::clamp(0.5f * edge + 0.5f * wave + 0.1f * noise, 0.f, 1.f));
        }
    }
    return m;
}

}  // namespace

const char* backendName(Backend backend) {
    switch (backend) {
        case Backend::Cpu: return "CPU";
        case Backend::Xnnpack: return "XNNPACK";
        case Backend::Nnapi: return "NNAPI";
        case Backend::Gpu: return "GPU";
    }
    return "?";
}

int TileGrid::x(int i) const { return std::min(i * tileW, width - tileW); }
int TileGrid::y(int j) const { return std::min(j * tileH, height - tileH); }

TileGrid planTiles(int width, int height, int maxTile, bool fixed) {
    TileGrid g;
    if (width <= 0 || height <= 0 || maxTile <= 0) return g;
    if (fixed) {
        g.tileW = g.tileH = maxTile;
        g.width = std::max(width, maxTile);
        g.height = std::max(height, maxTile);
        g.tilesX = (g.width + maxTile - 1) / maxTile;
        g.tilesY = (g.height + maxTile - 1) / maxTile;
    } else {
        g.width = width;
        g.height = height;
        g.tilesX = (width + maxTile - 1) / maxTile;
        g.tilesY = (height + maxTile - 1) / maxTile;
        g.tileW = (width + g.tilesX - 1) / g.tilesX;
        g.tileH = (height + g.tilesY - 1) / g.tilesY;
    }
    return g;
}

void limitHalos(const cv::Mat& guide, const Finish& finish, cv::Mat& out) {
    const int b = kGuideBorder;
    if (guide.cols <= 2 * b || guide.rows <= 2 * b) return;
    if (out.cols != (guide.cols - 2 * b) * kScale || out.rows != (guide.rows - 2 * b) * kScale) return;
    const int window = std::clamp(finish.window | 1, 1, 2 * b - 1);  // odd, inside the border
    const cv::Mat kernel = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(window, window));
    cv::Mat lo, hi;
    cv::erode(guide, lo, kernel, cv::Point(-1, -1), 1, cv::BORDER_REPLICATE);
    cv::dilate(guide, hi, kernel, cv::Point(-1, -1), 1, cv::BORDER_REPLICATE);
    // margin = contrast x local range + floor, on both sides
    cv::Mat margin = (hi - lo) * finish.contrast + cv::Scalar::all(finish.floor);
    lo -= margin;
    hi += margin;
    // Up to the output's pixel grid (pixel centers line up: the border is b input pixels).
    const cv::Size up(guide.cols * kScale, guide.rows * kScale);
    const cv::Rect inner(b * kScale, b * kScale, out.cols, out.rows);
    cv::Mat loUp, hiUp;
    cv::resize(lo, loUp, up, 0, 0, cv::INTER_LINEAR);
    cv::resize(hi, hiUp, up, 0, 0, cv::INTER_LINEAR);
    cv::max(out, loUp(inner), out);
    cv::min(out, hiUp(inner), out);
}

bool loadEnhanceModel(const char* data, size_t size) {
    if (!data || size == 0) return false;
    try {
        // Check the graph made by tools/zoom-enhance/export_dni.py ("input" + "denoise" ->
        // "output") on the original bytes, then that the denoise input can be fixed.
        Ort::SessionOptions options;
        options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_DISABLE_ALL);
        options.SetIntraOpNumThreads(1);
        Ort::Session check(ortEnv(), data, size, options);
        if (check.GetInputCount() != 2 || check.GetOutputCount() != 1) return false;
        Ort::AllocatorWithDefaultOptions allocator;
        std::vector<std::string> names;
        for (size_t i = 0; i < 2; ++i) names.emplace_back(check.GetInputNameAllocated(i, allocator).get());
        if (std::find(names.begin(), names.end(), "input") == names.end() ||
            std::find(names.begin(), names.end(), "denoise") == names.end()) {
            return false;
        }
        if (std::string(check.GetOutputNameAllocated(0, allocator).get()) != "output") return false;
        if (onnxpin::pinScalarInput(data, size, "denoise", 0.f).empty()) return false;
        std::lock_guard<std::mutex> lock(net().mutex);
        net().model.assign(data, data + size);
        net().session.reset();
        net().key = SessionKey{};
        net().probeReference.clear();
        net().loaded = true;
        return true;
    } catch (const std::exception&) {  // Ort::Exception, std::bad_alloc
        return false;
    }
}

bool enhanceModelLoaded() {
    std::lock_guard<std::mutex> lock(net().mutex);
    return net().loaded;
}

void setBackend(Backend backend) {
    std::lock_guard<std::mutex> lock(net().mutex);
    net().backend = backend;
    net().broken[static_cast<int>(backend)] = false;
}

Backend currentBackend() {
    std::lock_guard<std::mutex> lock(net().mutex);
    return net().backend;
}

Probe probeBackend(Backend backend) {
    Probe probe;
    std::lock_guard<std::mutex> lock(net().mutex);
    if (!net().loaded) return probe;
    const int run = kProbeTile + 2 * kPad;
    const cv::Mat pattern = probePattern(run);
    std::vector<float> blob(3 * static_cast<size_t>(run) * run);
    std::vector<cv::Mat> planes;
    for (int c = 0; c < 3; ++c) planes.emplace_back(run, run, CV_32F, blob.data() + c * run * run);
    cv::split(pattern, planes);
    const int denoise = quantize(0.25f);
    // Times [session] (best of two after a warm-up run, which also compiles; one when the
    // first is already no faster than [beat]) into [ms] and keeps its output.
    auto measure = [&](Ort::Session& session, double& ms, std::vector<float>& result, double beat) {
        Ort::Value warm = runOnce(session, blob, run, run);
        ms = 1e18;
        for (int i = 0; i < 2; ++i) {
            const auto start = std::chrono::steady_clock::now();
            Ort::Value out = runOnce(session, blob, run, run);
            ms = std::min(ms, millisSince(start));
            const float* p = out.GetTensorData<float>();
            result.assign(p, p + out.GetTensorTypeAndShapeInfo().GetElementCount());
            if (beat > 0 && ms >= beat) break;  // too slow to be chosen: spare the second run
        }
    };
    net().session.reset();  // one session at a time
    net().key = SessionKey{};
    std::vector<float>& reference = net().probeReference;
    std::vector<float> result;
    if (reference.empty()) {
        try {
            auto cpu = makeSession(net().model, Backend::Cpu, denoise, run, run);
            measure(*cpu, net().probeCpuMs, reference, 0);
        } catch (const std::exception&) {
            reference.clear();
            return probe;
        }
    }
    probe.cpuMs = net().probeCpuMs;
    if (backend == Backend::Cpu) {
        probe.ok = true;
        probe.ms = probe.cpuMs;
        return probe;
    }
    try {
        auto session = makeSession(net().model, backend, denoise, run, run);
        measure(*session, probe.ms, result, probe.cpuMs);
    } catch (const std::exception&) {
        return probe;
    }
    if (result.size() != reference.size() || result.empty()) return probe;
    double sum = 0;
    float worst = 0;
    for (size_t i = 0; i < result.size(); ++i) {
        const float d = std::fabs(std::clamp(result[i], 0.f, 1.f) - std::clamp(reference[i], 0.f, 1.f));
        worst = std::max(worst, std::isfinite(d) ? d : 1.f);
        sum += std::isfinite(d) ? d : 1.0;
    }
    probe.ok = true;
    probe.maxDiff = worst;
    probe.meanDiff = static_cast<float>(sum / result.size());
    return probe;
}

bool enhance(const cv::Mat& rgba, cv::Size input, float denoise, cv::Mat& dst, Stats* stats) {
    return enhance(rgba, input, denoise, Finish{}, dst, stats);
}

bool enhance(const cv::Mat& rgba, cv::Size input, float denoise, const Finish& finish, cv::Mat& dst, Stats* stats) {
    if (rgba.empty() || rgba.type() != CV_8UC4 || dst.empty() || dst.type() != CV_8UC4) return false;
    if (input.width < 8 || input.height < 8) return false;
    std::lock_guard<std::mutex> lock(net().mutex);
    if (!net().loaded) return false;
    try {
        const auto start = std::chrono::steady_clock::now();
        // 1. Down to the detail the photo really holds (the zoomed-in crop of the sensor that
        //    the camera stretched to full size), or to the device's budget if that is smaller.
        cv::Mat small, rgb;
        cv::resize(rgba, small, input, 0, 0, cv::INTER_AREA);
        cv::cvtColor(small, rgb, cv::COLOR_RGBA2RGB);
        small.release();
        rgb.convertTo(rgb, CV_32FC3, 1.0 / 255.0);

        // 2. 4x by the network, on the chosen backend; the CPU redoes the photo if that fails.
        const int level = quantize(denoise);
        Backend backend = net().broken[static_cast<int>(net().backend)] ? Backend::Cpu : net().backend;
        bool fellBack = false;
        cv::Mat big;
        int tiles = 0;
        if (backend != Backend::Cpu) {
            try {
                tiles = upscale(rgb, backend, level, finish, big);
            } catch (const std::exception&) {
                net().broken[static_cast<int>(backend)] = true;
                net().session.reset();
                net().key = SessionKey{};
                big.release();
                fellBack = true;
                backend = Backend::Cpu;
            }
        }
        if (backend == Backend::Cpu) tiles = upscale(rgb, Backend::Cpu, level, finish, big);
        rgb.release();
        const double networkMs = millisSince(start);

        // 3. To the photo's own size.
        const bool shrink = dst.cols <= big.cols && dst.rows <= big.rows;
        cv::Mat sized;
        cv::resize(big, sized, dst.size(), 0, 0, shrink ? cv::INTER_AREA : cv::INTER_CUBIC);
        cv::cvtColor(sized, dst, cv::COLOR_RGB2RGBA);
        if (stats) {
            stats->tiles = tiles;
            stats->networkMs = networkMs;
            stats->totalMs = millisSince(start);
            stats->backend = backend;
            stats->fellBack = fellBack;
        }
        return true;
    } catch (const std::exception&) {  // Ort::Exception, cv::Exception, std::bad_alloc
        return false;
    }
}

}  // namespace zoom
