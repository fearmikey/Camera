// Zoom Enhance: AI upscaling for photos taken at high digital zoom. See ZoomEnhanceNet.hpp.

#include "ZoomEnhanceNet.hpp"

#include <onnxruntime_cxx_api.h>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace zoom {
namespace {

// The network upscales 4x.
constexpr int kScale = 4;
// The image is cut into equal tiles of at most kMaxTile x kMaxTile input pixels, each run with
// kPad pixels of its neighbors (or of the mirrored image edge) around it; only the middle of
// each result is kept, so tiles meet without visible seams (measured on a desktop: 0.26 mean
// absolute difference from a whole-image run inside the frame, about 1 within 8 px of a seam).
// All tiles of a photo have one size; per-run memory stays under about 25 MB per 64-channel
// activation.
constexpr int kMaxTile = 256;
constexpr int kPad = 16;

// Like PortraitDepthNet.cpp (measured on a Pixel 10 Pro XL: 4 threads beat 6 and 8 there).
constexpr int kThreads = 4;

struct EnhanceNet {
    std::mutex mutex;
    std::unique_ptr<Ort::Session> session;
};

EnhanceNet gNet;

Ort::Env& ortEnv() {
    // ONNX Runtime keeps one environment per process; this shares the depth network's.
    static Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "zoom-enhance");
    return env;
}

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

}  // namespace

bool loadEnhanceModel(const char* data, size_t size) {
    if (!data || size == 0) return false;
    try {
        Ort::SessionOptions options;
        options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
        options.SetIntraOpNumThreads(kThreads);
        options.SetInterOpNumThreads(1);
        // Runs in the background beside the live camera: sleep between runs instead of spinning.
        options.AddConfigEntry("session.intra_op.allow_spinning", "0");
        auto session = std::make_unique<Ort::Session>(ortEnv(), data, size, options);
        // The graph made by tools/zoom-enhance/export_dni.py: "input" + "denoise" -> "output".
        if (session->GetInputCount() != 2 || session->GetOutputCount() != 1) return false;
        Ort::AllocatorWithDefaultOptions allocator;
        std::vector<std::string> names;
        for (size_t i = 0; i < 2; ++i) names.emplace_back(session->GetInputNameAllocated(i, allocator).get());
        if (std::find(names.begin(), names.end(), "input") == names.end() ||
            std::find(names.begin(), names.end(), "denoise") == names.end()) {
            return false;
        }
        if (std::string(session->GetOutputNameAllocated(0, allocator).get()) != "output") return false;
        std::lock_guard<std::mutex> lock(gNet.mutex);
        gNet.session = std::move(session);
        return true;
    } catch (const std::exception&) {  // Ort::Exception, std::bad_alloc
        return false;
    }
}

bool enhanceModelLoaded() {
    std::lock_guard<std::mutex> lock(gNet.mutex);
    return gNet.session != nullptr;
}

bool enhance(const cv::Mat& rgba, cv::Size input, float denoise, cv::Mat& dst, Stats* stats) {
    if (rgba.empty() || rgba.type() != CV_8UC4 || dst.empty() || dst.type() != CV_8UC4) return false;
    if (input.width < 8 || input.height < 8) return false;
    std::lock_guard<std::mutex> lock(gNet.mutex);
    if (!gNet.session) return false;
    try {
        const auto start = std::chrono::steady_clock::now();
        // 1. Down to the detail the photo really holds (the zoomed-in crop of the sensor that
        //    the camera stretched to full size), or to the device's budget if that is smaller.
        cv::Mat small, rgb;
        cv::resize(rgba, small, input, 0, 0, cv::INTER_AREA);
        cv::cvtColor(small, rgb, cv::COLOR_RGBA2RGB);
        small.release();
        rgb.convertTo(rgb, CV_32FC3, 1.0 / 255.0);

        // 2. 4x by the network, tile by tile: as few tiles as kMaxTile allows, sized to split
        //    the image evenly (the last one of a row or column is moved back to end at the
        //    image's edge, overlapping its neighbor by under a tile's rounding). The image gets
        //    kPad of mirrored edge all around for the outer tiles' context.
        const int width = input.width;
        const int height = input.height;
        const int tilesX = (width + kMaxTile - 1) / kMaxTile;
        const int tilesY = (height + kMaxTile - 1) / kMaxTile;
        const int tileW = (width + tilesX - 1) / tilesX;
        const int tileH = (height + tilesY - 1) / tilesY;
        const int runW = tileW + 2 * kPad;
        const int runH = tileH + 2 * kPad;
        cv::Mat padded;
        cv::copyMakeBorder(rgb, padded, kPad, kPad, kPad, kPad, cv::BORDER_REFLECT_101);
        rgb.release();
        cv::Mat big(height * kScale, width * kScale, CV_8UC3);

        const float strength = std::clamp(denoise, 0.f, 1.f);
        const int64_t inputShape[4] = {1, 3, runH, runW};
        const int64_t denoiseShape[1] = {1};
        float denoiseValue = strength;
        const Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
        const char* inputNames[] = {"input", "denoise"};
        const char* outputNames[] = {"output"};
        const int outW = runW * kScale;
        const int outH = runH * kScale;
        const size_t plane = static_cast<size_t>(outW) * outH;
        const cv::Rect keep(kPad * kScale, kPad * kScale, tileW * kScale, tileH * kScale);
        // The network's input, 1 x 3 x runH x runW (channel planes), filled per tile.
        const size_t inPlane = static_cast<size_t>(runW) * runH;
        std::vector<float> blob(3 * inPlane);
        std::vector<cv::Mat> inPlanes;
        for (int c = 0; c < 3; ++c) inPlanes.emplace_back(runH, runW, CV_32F, blob.data() + c * inPlane);
        std::vector<cv::Mat> channels(3);
        for (int ty = 0; ty < tilesY; ++ty) {
            const int y = std::min(ty * tileH, height - tileH);
            for (int tx = 0; tx < tilesX; ++tx) {
                const int x = std::min(tx * tileW, width - tileW);
                cv::split(padded(cv::Rect(x, y, runW, runH)), inPlanes);  // into blob
                Ort::Value tensors[2] = {
                        Ort::Value::CreateTensor<float>(memory, blob.data(), blob.size(), inputShape, 4),
                        Ort::Value::CreateTensor<float>(memory, &denoiseValue, 1, denoiseShape, 1),
                };
                std::vector<Ort::Value> outputs =
                        gNet.session->Run(Ort::RunOptions{nullptr}, inputNames, tensors, 2, outputNames, 1);
                if (outputs.empty() || !outputs[0].IsTensor()) return false;
                const Ort::TensorTypeAndShapeInfo info = outputs[0].GetTensorTypeAndShapeInfo();
                if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT ||
                    info.GetElementCount() != 3 * plane) {
                    return false;
                }
                const float* out = outputs[0].GetTensorData<float>();
                for (int c = 0; c < 3; ++c) {
                    channels[c] = cv::Mat(outH, outW, CV_32F, const_cast<float*>(out + c * plane))(keep);
                }
                cv::Mat merged;
                cv::merge(channels, merged);
                // 0..1 (the network overshoots a little at edges) to 8 bits; convertTo saturates.
                merged.convertTo(big(cv::Rect(x * kScale, y * kScale, tileW * kScale, tileH * kScale)),
                                 CV_8UC3, 255.0);
            }
        }
        padded.release();
        const double networkMs = millisSince(start);

        // 3. To the photo's own size.
        const bool shrink = dst.cols <= big.cols && dst.rows <= big.rows;
        cv::Mat sized;
        cv::resize(big, sized, dst.size(), 0, 0, shrink ? cv::INTER_AREA : cv::INTER_CUBIC);
        cv::cvtColor(sized, dst, cv::COLOR_RGB2RGBA);
        if (stats) {
            stats->tiles = tilesX * tilesY;
            stats->networkMs = networkMs;
            stats->totalMs = millisSince(start);
        }
        return true;
    } catch (const std::exception&) {  // Ort::Exception, cv::Exception, std::bad_alloc
        return false;
    }
}

}  // namespace zoom
