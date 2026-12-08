// Desktop harness for Zoom Enhance (app/src/main/cpp/ZoomEnhanceNet.cpp, OnnxPin.cpp).
//
//   zoom_enhance selftest
//       Checks that fail the run: the denoise-pinned graph gives the same output as the
//       original one (three strengths), tile plans, the halo limiter, CPU fallback when the
//       chosen backend is missing (no NNAPI or WebGPU on a desktop), and the probe.
//   zoom_enhance enhance <in.ppm> <out.ppm> <inputW> <inputH> <denoise> [outW outH] [--no-limiter]
//       One photo through zoom::enhance (output at the input file's size unless outW outH).
//   zoom_enhance time <inputW> <inputH> [reps]
//       Times zoom::enhance on a synthetic photo for that network input size.
//   zoom_enhance backends [id]
//       Probes every backend (or the one with that zoom::Backend value) and runs a photo on each, compared with the CPU's (also builds
//       for Android with the NDK, to check NNAPI and WebGPU on a device; see README.md).
#include "OnnxPin.hpp"
#include "ZoomEnhanceNet.hpp"

#include <onnxruntime_cxx_api.h>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

namespace {

std::vector<char> readFile(const char* path) {
    std::ifstream f(path, std::ios::binary);
    return std::vector<char>((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
}

bool loadModel() {
    const std::vector<char> model = readFile(ZOOM_MODEL_FILE);
    if (model.empty() || !zoom::loadEnhanceModel(model.data(), model.size())) {
        std::fprintf(stderr, "cannot load %s\n", ZOOM_MODEL_FILE);
        return false;
    }
    return true;
}

// Binary PPM (P6, 8 bits) <-> RGBA.
cv::Mat readPpm(const char* path) {
    std::ifstream f(path, std::ios::binary);
    std::string magic;
    int w = 0, h = 0, maxv = 0;
    f >> magic >> w >> h >> maxv;
    f.get();
    if (magic != "P6" || w <= 0 || h <= 0 || maxv != 255) return {};
    cv::Mat rgb(h, w, CV_8UC3);
    f.read(reinterpret_cast<char*>(rgb.data), static_cast<std::streamsize>(rgb.total() * 3));
    if (!f) return {};
    cv::Mat rgba;
    cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
    return rgba;
}

bool writePpm(const char* path, const cv::Mat& rgba) {
    cv::Mat rgb;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    std::ofstream f(path, std::ios::binary);
    f << "P6\n" << rgb.cols << " " << rgb.rows << "\n255\n";
    f.write(reinterpret_cast<const char*>(rgb.data), static_cast<std::streamsize>(rgb.total() * 3));
    return static_cast<bool>(f);
}

int failures = 0;

void check(bool ok, const std::string& what) {
    std::printf("%s %s\n", ok ? "ok  " : "FAIL", what.c_str());
    if (!ok) ++failures;
}

// The original graph (denoise as an input) vs the pinned one, on random input.
void checkPin() {
    const std::vector<char> model = readFile(ZOOM_MODEL_FILE);
    Ort::Env env(ORT_LOGGING_LEVEL_ERROR, "harness");
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(4);
    Ort::Session original(env, model.data(), model.size(), options);
    const int side = 48;
    std::vector<float> input(3 * side * side);
    uint32_t seed = 7;
    for (float& v : input) {
        seed = seed * 1664525u + 1013904223u;
        v = static_cast<float>(seed >> 8) / 16777216.f;
    }
    const int64_t shape[4] = {1, 3, side, side};
    const int64_t scalar[1] = {1};
    const Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
    const char* outNames[] = {"output"};
    check(onnxpin::pinScalarInput(model.data(), model.size(), "nope", 0.f).empty(), "pin refuses a missing input");
    check(onnxpin::pinScalarInput(model.data(), 100, "denoise", 0.f).empty(), "pin refuses truncated bytes");
    for (float d : {0.f, 0.3f, 1.f}) {
        Ort::Value inA[2] = {Ort::Value::CreateTensor<float>(memory, input.data(), input.size(), shape, 4),
                             Ort::Value::CreateTensor<float>(memory, &d, 1, scalar, 1)};
        const char* namesA[] = {"input", "denoise"};
        auto a = original.Run(Ort::RunOptions{nullptr}, namesA, inA, 2, outNames, 1);
        const std::string pinned = onnxpin::pinScalarInput(model.data(), model.size(), "denoise", d);
        Ort::Session session(env, pinned.data(), pinned.size(), options);
        Ort::Value inB = Ort::Value::CreateTensor<float>(memory, input.data(), input.size(), shape, 4);
        const char* namesB[] = {"input"};
        auto b = session.Run(Ort::RunOptions{nullptr}, namesB, &inB, 1, outNames, 1);
        const float* pa = a[0].GetTensorData<float>();
        const float* pb = b[0].GetTensorData<float>();
        const size_t n = a[0].GetTensorTypeAndShapeInfo().GetElementCount();
        float worst = 0;
        for (size_t i = 0; i < n; ++i) worst = std::max(worst, std::fabs(pa[i] - pb[i]));
        char line[160];
        std::snprintf(line, sizeof line, "pinned graph at denoise %.1f: %zu inputs, max difference %.2g", d,
                      session.GetInputCount(), worst);
        check(session.GetInputCount() == 1 && worst < 1e-4f, line);
    }
}

void checkTiles() {
    const zoom::TileGrid even = zoom::planTiles(1155, 866, 384, false);
    check(even.tilesX == 4 && even.tilesY == 3 && even.tileW == 289 && even.tileH == 289 && even.x(3) == 1155 - 289,
          "even tiles: 1155x866 -> 4x3 of 289x289");
    const zoom::TileGrid fixed = zoom::planTiles(600, 200, 256, true);
    check(fixed.tilesX == 3 && fixed.tilesY == 1 && fixed.tileW == 256 && fixed.height == 256 && fixed.x(2) == 344,
          "fixed tiles: 600x200 -> 3x1 of 256, padded to 256 high, last at 344");
    const zoom::TileGrid tiny = zoom::planTiles(8, 8, 256, false);
    check(tiny.tilesX == 1 && tiny.tileW == 8, "even tiles: 8x8 -> one tile");
}

void checkLimiter() {
    // Input: a dark stroke (0.2) on white (0.9). Output: the stroke at 0.2, an overshoot to
    // -0.3 right next to it, a dark rim (0.0) in the flat paper far from it, the rest 0.9.
    const int b = zoom::kGuideBorder, w = 16;
    cv::Mat guide(w + 2 * b, w + 2 * b, CV_32FC3, cv::Scalar::all(0.9));
    guide(cv::Rect(b + 6, 0, 2, w + 2 * b)).setTo(cv::Scalar::all(0.2));
    cv::Mat out(w * 4, w * 4, CV_32FC3, cv::Scalar::all(0.9));
    out(cv::Rect(24, 0, 8, w * 4)).setTo(cv::Scalar::all(0.2));
    out(cv::Rect(22, 0, 2, w * 4)).setTo(cv::Scalar::all(-0.3));  // overshoot next to the stroke
    out(cv::Rect(60, 0, 2, w * 4)).setTo(cv::Scalar::all(0.0));   // rim far from it (flat area)
    zoom::Finish finish;
    zoom::limitHalos(guide, finish, out);
    const float nearRim = out.at<cv::Vec3f>(10, 22)[0];
    const float farRim = out.at<cv::Vec3f>(10, 60)[0];
    const float stroke = out.at<cv::Vec3f>(10, 27)[0];
    const float paper = out.at<cv::Vec3f>(10, 45)[0];
    char line[200];
    std::snprintf(line, sizeof line, "halo limiter: overshoot by the stroke -0.3 -> %.3f, rim in flat paper 0 -> %.3f, "
                  "stroke %.2f, paper %.2f kept", nearRim, farRim, stroke, paper);
    check(nearRim > -0.1f && nearRim < 0.0f && farRim > 0.85f && std::fabs(stroke - 0.2f) < 1e-6f &&
          std::fabs(paper - 0.9f) < 1e-6f, line);
}

cv::Mat syntheticPhoto(int w, int h) {
    cv::Mat m(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int v = ((x / 40 + y / 30) % 2) ? 200 : 60;
            m.at<cv::Vec4b>(y, x) = cv::Vec4b(static_cast<uchar>(v), static_cast<uchar>((x * 255) / w),
                                              static_cast<uchar>((y * 255) / h), 255);
        }
    }
    cv::GaussianBlur(m, m, cv::Size(0, 0), 2.0);
    return m;
}

void checkBackends() {
    const cv::Mat photo = syntheticPhoto(640, 480);
    cv::Mat cpuOut(480, 640, CV_8UC4), gpuOut(480, 640, CV_8UC4);
    zoom::Stats stats;
    zoom::setBackend(zoom::Backend::Cpu);
    check(zoom::enhance(photo, cv::Size(160, 120), 0.25f, cpuOut, &stats) && stats.backend == zoom::Backend::Cpu &&
          !stats.fellBack, "CPU run");
    zoom::setBackend(zoom::Backend::Gpu);  // no WebGPU in the desktop wheel
    const bool ok = zoom::enhance(photo, cv::Size(160, 120), 0.25f, gpuOut, &stats);
    check(ok && stats.backend == zoom::Backend::Cpu && stats.fellBack, "missing GPU backend falls back to the CPU");
    check(ok && cv::norm(cpuOut, gpuOut, cv::NORM_INF) == 0, "fallback result equals the CPU run");
    check(zoom::enhance(photo, cv::Size(160, 120), 0.25f, gpuOut, &stats) && !stats.fellBack &&
          stats.backend == zoom::Backend::Cpu, "a failed backend is not retried for the next photo");
    zoom::setBackend(zoom::Backend::Cpu);

    const zoom::Probe cpu = zoom::probeBackend(zoom::Backend::Cpu);
    char line[160];
    std::snprintf(line, sizeof line, "probe CPU: %.0f ms per probe tile", cpu.ms);
    check(cpu.ok && cpu.ms > 0, line);
    check(!zoom::probeBackend(zoom::Backend::Nnapi).ok, "probe NNAPI: unavailable on a desktop");
    check(!zoom::probeBackend(zoom::Backend::Gpu).ok, "probe GPU: unavailable in the desktop wheel");
    const zoom::Probe xnn = zoom::probeBackend(zoom::Backend::Xnnpack);
    std::snprintf(line, sizeof line, "probe XNNPACK: %s", xnn.ok ? "ran (unexpected in the desktop wheel)" : "unavailable");
    std::printf("info %s\n", line);
}

int selftest() {
    checkPin();
    checkTiles();
    checkLimiter();
    if (!loadModel()) return 1;
    checkBackends();
    std::printf("%s\n", failures ? "SELFTEST FAILED" : "selftest passed");
    return failures ? 1 : 0;
}

int backends(int only) {
    if (!loadModel()) return 1;
    const cv::Mat photo = syntheticPhoto(1024, 768);
    cv::Mat cpuOut(photo.rows, photo.cols, CV_8UC4);
    zoom::Stats stats;
    zoom::setBackend(zoom::Backend::Cpu);
    if (!zoom::enhance(photo, cv::Size(300, 225), 0.25f, cpuOut, &stats)) return 1;
    std::printf("CPU photo: %d tiles, network %.0f ms\n", stats.tiles, stats.networkMs);
    for (int b = 1; b < zoom::kBackendCount; ++b) {
        if (only > 0 && b != only) continue;
        const auto backend = static_cast<zoom::Backend>(b);
        const zoom::Probe p = zoom::probeBackend(backend);
        std::printf("%s probe: %s, %.0f ms vs CPU %.0f ms, max diff %.4f, mean diff %.5f\n", zoom::backendName(backend),
                    p.ok ? "ran" : "unavailable", p.ms, p.cpuMs, p.maxDiff, p.meanDiff);
        zoom::setBackend(backend);
        cv::Mat out(photo.rows, photo.cols, CV_8UC4);
        const bool ok = zoom::enhance(photo, cv::Size(300, 225), 0.25f, out, &stats);
        std::printf("%s photo: %s on %s%s, %d tiles, network %.0f ms, max diff from CPU %.0f, mean %.3f (8-bit)\n",
                    zoom::backendName(backend), ok ? "done" : "FAILED", zoom::backendName(stats.backend),
                    stats.fellBack ? " (fell back)" : "", stats.tiles, stats.networkMs,
                    ok ? cv::norm(out, cpuOut, cv::NORM_INF) : -1.0,
                    ok ? cv::norm(out, cpuOut, cv::NORM_L1) / static_cast<double>(out.total() * 4) : -1.0);
    }
    zoom::setBackend(zoom::Backend::Cpu);
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc >= 2 && std::strcmp(argv[1], "selftest") == 0) return selftest();
    if (argc >= 2 && std::strcmp(argv[1], "backends") == 0) return backends(argc >= 3 ? std::atoi(argv[2]) : 0);
    if (argc >= 7 && std::strcmp(argv[1], "enhance") == 0) {
        const cv::Mat photo = readPpm(argv[2]);
        if (photo.empty()) return 2;
        zoom::Finish finish;
        int outW = photo.cols, outH = photo.rows;
        for (int i = 7; i < argc; ++i) {
            if (std::strcmp(argv[i], "--no-limiter") == 0) {
                finish.enabled = false;
            } else if (i + 1 < argc) {
                outW = std::atoi(argv[i]);
                outH = std::atoi(argv[++i]);
            }
        }
        if (!loadModel()) return 1;
        cv::Mat out(outH, outW, CV_8UC4);
        zoom::Stats stats;
        if (!zoom::enhance(photo, cv::Size(std::atoi(argv[4]), std::atoi(argv[5])), static_cast<float>(std::atof(argv[6])),
                           finish, out, &stats)) {
            return 1;
        }
        std::printf("%s: %d tiles, network %.0f ms, total %.0f ms\n", argv[2], stats.tiles, stats.networkMs, stats.totalMs);
        return writePpm(argv[3], out) ? 0 : 1;
    }
    if (argc >= 4 && std::strcmp(argv[1], "time") == 0) {
        const int iw = std::atoi(argv[2]), ih = std::atoi(argv[3]);
        const int reps = argc >= 5 ? std::atoi(argv[4]) : 2;
        if (!loadModel()) return 1;
        const cv::Mat photo = syntheticPhoto(iw * 3, ih * 3);
        cv::Mat out(photo.rows, photo.cols, CV_8UC4);
        zoom::Stats stats;
        double best = 1e18;
        for (int r = 0; r < reps; ++r) {
            if (!zoom::enhance(photo, cv::Size(iw, ih), 0.25f, out, &stats)) return 1;
            best = std::min(best, stats.totalMs);
        }
        std::printf("input %dx%d: %d tiles, best total %.0f ms (%.2f s per input megapixel)\n", iw, ih, stats.tiles,
                    best, best / 1000.0 / (iw * ih / 1e6));
        return 0;
    }
    std::fprintf(stderr, "usage: zoom_enhance selftest | enhance <in.ppm> <out.ppm> <inW> <inH> <denoise> [outW outH] "
                         "[--no-limiter] | time <inW> <inH> [reps] | backends [id]\n");
    return 2;
}
