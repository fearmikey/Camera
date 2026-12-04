// Depth estimation networks for Portrait. See PortraitDepthNet.hpp.

#include "PortraitDepthNet.hpp"

#include <onnxruntime_cxx_api.h>
#include <opencv2/dnn.hpp>
#include <opencv2/imgproc.hpp>

#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace portrait {
namespace {

// Depth Anything V2 Small: square RGB input in patches of 14 (518 = 37 x 14 for photos, 266 =
// 19 x 14 for the viewfinder), ImageNet mean / deviation. The upstream graph's input is
// pixel_values [batch_size, 3, height, width]; each session fixes those free dimensions, which
// lets ONNX Runtime plan for one size (the 266 px session ran in 0.17 s instead of 0.26 s on a
// Pixel 10 Pro XL).
constexpr int kCaptureSide = 518;
constexpr int kPreviewSide = 266;

// Like OpenCV's pool (kOpenCvThreads in vision_jni.cpp): on a Pixel 10 Pro XL (Tensor G5,
// 1 + 5 + 2 cores) 4 threads ran the photo network in 0.96 s, 6 no faster, 8 slower.
constexpr int kThreads = 4;

// One session with its own lock, so the viewfinder's depth run never holds up a photo's.
struct DepthNet {
    std::mutex mutex;
    std::unique_ptr<Ort::Session> session;
    std::string inputName;
    std::string outputName;
    int side = 0;
};

DepthNet gCapture;
DepthNet gPreview;

Ort::Env& ortEnv() {
    static Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "portrait-depth");
    return env;
}

bool load(DepthNet& target, int side, const char* data, size_t size) {
    if (!data || size == 0) return false;
    try {
        Ort::SessionOptions options;
        options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
        options.SetIntraOpNumThreads(kThreads);
        options.SetInterOpNumThreads(1);
        // Worker threads sleep between runs instead of spinning: the camera needs those cores,
        // and a run every second or so gains nothing from spinning.
        options.AddConfigEntry("session.intra_op.allow_spinning", "0");
        options.AddFreeDimensionOverrideByName("batch_size", 1);
        options.AddFreeDimensionOverrideByName("height", side);
        options.AddFreeDimensionOverrideByName("width", side);
        auto session = std::make_unique<Ort::Session>(ortEnv(), data, size, options);
        if (session->GetInputCount() != 1 || session->GetOutputCount() < 1) return false;
        Ort::AllocatorWithDefaultOptions allocator;
        const std::string inputName = session->GetInputNameAllocated(0, allocator).get();
        const std::string outputName = session->GetOutputNameAllocated(0, allocator).get();
        std::lock_guard<std::mutex> lock(target.mutex);
        target.session = std::move(session);
        target.inputName = inputName;
        target.outputName = outputName;
        target.side = side;
        return true;
    } catch (const std::exception&) {  // Ort::Exception, std::bad_alloc
        return false;
    }
}

bool loaded(DepthNet& n) {
    std::lock_guard<std::mutex> lock(n.mutex);
    return n.session != nullptr;
}

cv::Mat run(DepthNet& n, const cv::Mat& rgba) {
    CV_Assert(rgba.type() == CV_8UC4 && !rgba.empty());
    std::lock_guard<std::mutex> lock(n.mutex);
    if (!n.session) return {};
    try {
        cv::Mat small, rgb;
        cv::resize(rgba, small, cv::Size(n.side, n.side), 0, 0, cv::INTER_AREA);
        cv::cvtColor(small, rgb, cv::COLOR_RGBA2RGB);
        rgb.convertTo(rgb, CV_32FC3, 1.0 / 255.0);
        cv::subtract(rgb, cv::Scalar(0.485, 0.456, 0.406), rgb);
        cv::divide(rgb, cv::Scalar(0.229, 0.224, 0.225), rgb);
        cv::Mat blob = cv::dnn::blobFromImage(rgb);  // 1 x 3 x side x side, contiguous
        const int64_t shape[4] = {1, 3, n.side, n.side};
        const Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
        Ort::Value input = Ort::Value::CreateTensor<float>(memory, blob.ptr<float>(), blob.total(), shape, 4);
        const char* inputNames[] = {n.inputName.c_str()};
        const char* outputNames[] = {n.outputName.c_str()};
        std::vector<Ort::Value> outputs =
                n.session->Run(Ort::RunOptions{nullptr}, inputNames, &input, 1, outputNames, 1);
        if (outputs.empty() || !outputs[0].IsTensor()) return {};
        // 1 x H x W (or 1 x 1 x H x W) inverse depth.
        const Ort::TensorTypeAndShapeInfo info = outputs[0].GetTensorTypeAndShapeInfo();
        const std::vector<int64_t> dims = info.GetShape();
        if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || dims.size() < 3) return {};
        const int64_t h = dims[dims.size() - 2], w = dims[dims.size() - 1];
        if (h < 8 || w < 8 || info.GetElementCount() != static_cast<size_t>(h * w)) return {};
        return cv::Mat(static_cast<int>(h), static_cast<int>(w), CV_32F,
                       const_cast<float*>(outputs[0].GetTensorData<float>()))
                .clone();
    } catch (const std::exception&) {  // Ort::Exception, cv::Exception, std::bad_alloc
        return {};
    }
}

}  // namespace

bool loadDepthModel(const char* data, size_t size) {
    // The viewfinder's session only with the photo's: both come from the same file.
    return load(gCapture, kCaptureSide, data, size) && load(gPreview, kPreviewSide, data, size);
}

bool depthModelLoaded() { return loaded(gCapture); }

cv::Mat relativeDisparity(const cv::Mat& rgba) { return run(gCapture, rgba); }

cv::Mat previewDisparity(const cv::Mat& rgba) {
    return loaded(gPreview) ? run(gPreview, rgba) : run(gCapture, rgba);
}

}  // namespace portrait
