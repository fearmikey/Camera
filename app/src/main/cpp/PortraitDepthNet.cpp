// Depth estimation network for Portrait. See PortraitDepthNet.hpp.

#include "PortraitDepthNet.hpp"

#include <opencv2/dnn.hpp>
#include <opencv2/imgproc.hpp>

#include <mutex>

namespace portrait {
namespace {

constexpr int kInputSide = 256;  // MiDaS small: 256 x 256 RGB, ImageNet mean / deviation

std::mutex gMutex;
cv::dnn::Net gNet;

}  // namespace

bool loadDepthModel(const char* data, size_t size) {
    if (!data || size == 0) return false;
    try {
        cv::dnn::Net net = cv::dnn::readNetFromONNX(data, size);
        if (net.empty()) return false;
        std::lock_guard<std::mutex> lock(gMutex);
        gNet = net;
        return true;
    } catch (const cv::Exception&) {
        return false;
    }
}

bool depthModelLoaded() {
    std::lock_guard<std::mutex> lock(gMutex);
    return !gNet.empty();
}

cv::Mat relativeDisparity(const cv::Mat& rgba) {
    CV_Assert(rgba.type() == CV_8UC4 && !rgba.empty());
    std::lock_guard<std::mutex> lock(gMutex);
    if (gNet.empty()) return {};
    try {
        cv::Mat small, rgb;
        cv::resize(rgba, small, cv::Size(kInputSide, kInputSide), 0, 0, cv::INTER_AREA);
        cv::cvtColor(small, rgb, cv::COLOR_RGBA2RGB);
        rgb.convertTo(rgb, CV_32FC3, 1.0 / 255.0);
        cv::subtract(rgb, cv::Scalar(0.485, 0.456, 0.406), rgb);
        cv::divide(rgb, cv::Scalar(0.229, 0.224, 0.225), rgb);
        gNet.setInput(cv::dnn::blobFromImage(rgb));
        const cv::Mat out = gNet.forward();
        // 1 x H x W (or 1 x 1 x H x W) inverse depth.
        if (out.dims < 3 || out.type() != CV_32F) return {};
        const int h = out.size[out.dims - 2], w = out.size[out.dims - 1];
        if (h < 8 || w < 8 || out.total() != static_cast<size_t>(h) * w) return {};
        return cv::Mat(h, w, CV_32F, const_cast<float*>(out.ptr<float>())).clone();
    } catch (const cv::Exception&) {
        return {};
    }
}

}  // namespace portrait
