// Person segmentation network for Portrait. See PortraitSegNet.hpp.

#include "PortraitSegNet.hpp"

#include <opencv2/dnn.hpp>
#include <opencv2/imgproc.hpp>

#include <mutex>

namespace portrait {
namespace {

constexpr int kInputSide = 192;  // PP-HumanSeg's input: 192 x 192 RGB, scaled to -1..1
// The outermost rows and columns of the output are unreliable: where a person leaves the
// frame (the chest at the bottom edge) they read as background, which would leave a blurred
// line along that edge. They are replaced by their inner neighbors.
constexpr int kEdge = 3;

std::mutex gMutex;
cv::dnn::Net gNet;

}  // namespace

bool loadSegmentationModel(const char* data, size_t size) {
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

bool segmentationModelLoaded() {
    std::lock_guard<std::mutex> lock(gMutex);
    return !gNet.empty();
}

cv::Mat personProbability(const cv::Mat& rgba) {
    CV_Assert(rgba.type() == CV_8UC4 && !rgba.empty());
    std::lock_guard<std::mutex> lock(gMutex);
    if (gNet.empty()) return {};
    try {
        cv::Mat small, rgb;
        cv::resize(rgba, small, cv::Size(kInputSide, kInputSide), 0, 0, cv::INTER_AREA);
        cv::cvtColor(small, rgb, cv::COLOR_RGBA2RGB);
        gNet.setInput(cv::dnn::blobFromImage(rgb, 1.0 / 127.5, cv::Size(), cv::Scalar(127.5, 127.5, 127.5)));
        const cv::Mat out = gNet.forward();
        // 1 x 2 x H x W class probabilities; channel 1 is "person".
        if (out.dims != 4 || out.size[1] != 2 || out.type() != CV_32F) return {};
        const int h = out.size[2], w = out.size[3];
        if (h <= 2 * kEdge || w <= 2 * kEdge) return {};
        const cv::Mat person(h, w, CV_32F, const_cast<float*>(out.ptr<float>(0, 1)));
        cv::Mat prob;
        cv::copyMakeBorder(person(cv::Rect(kEdge, kEdge, w - 2 * kEdge, h - 2 * kEdge)), prob, kEdge, kEdge, kEdge,
                           kEdge, cv::BORDER_REPLICATE);
        return prob;
    } catch (const cv::Exception&) {
        return {};
    }
}

}  // namespace portrait
