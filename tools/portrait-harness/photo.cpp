// Runs the app's Portrait pipeline (app/src/main/cpp/PortraitEngine.cpp with the networks of
// PortraitSegNet.cpp and PortraitDepthNet.cpp and the models from the app's assets) on a photo
// and writes
//   <outPrefix>_result.jpg  the blurred photo at full resolution
//   <outPrefix>_alpha.png   the subject matte
//   <outPrefix>_sheet.jpg   input | kept-sharp area in red, head boxes in green | result
//   <outPrefix>_preview.jpg the live viewfinder preview of the same frame (the blur overlay
//                           the app draws over the camera preview), when the model is used
//
// The head boxes come from, in this order:
//   1. the command line (--faces, --eyes, --no-faces);
//   2. the capture note the app stores in the EXIF user comment of Portrait photos
//      (PortraitSegmenter.captureNote: the boxes the phone's face detector found), so a
//      PORTRAIT_ORIGINAL photo reproduces what the phone did;
//   3. an estimate from OpenCV's Haar face cascade. The phone uses android.media.FaceDetector,
//      so this is only close to what it would have found.
//
// usage: portrait_photo <in.jpg> <outPrefix> [--strength s] [--no-faces]
//                       [--faces l,t,r,b[|l,t,r,b...]]   normalized 0..1
//                       [--eyes midX,midY,distance]...   pixels, one per person
//                       [--no-model]                     GrabCut only, as without the network
//                       [--model file.onnx]              another PP-HumanSeg-style model
//                       [--no-depth]                     uniform blur, as without the depth model
//                       [--depth-model file.onnx]        another depth model with the same input and output
//                       [--focus x,y]                    a held tap, normalized (else the note's focus=)
#include "PortraitDepthNet.hpp"
#include "PortraitEngine.hpp"
#include "PortraitSegNet.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/objdetect.hpp>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <sstream>
#include <string>
#include <vector>

namespace {

std::vector<std::string> split(const std::string& s, char sep) {
    std::vector<std::string> parts;
    std::stringstream in(s);
    std::string part;
    while (std::getline(in, part, sep)) parts.push_back(part);
    return parts;
}

std::vector<float> floats(const std::string& s) {
    std::vector<float> v;
    for (const auto& part : split(s, ',')) v.push_back(std::stof(part));
    return v;
}

// "l,t,r,b|l,t,r,b" (normalized) -> head boxes.
std::vector<cv::Rect2f> parseBoxes(const std::string& s) {
    std::vector<cv::Rect2f> boxes;
    for (const auto& part : split(s, '|')) {
        if (part.empty()) continue;
        const auto v = floats(part);
        if (v.size() == 4 && v[2] > v[0] && v[3] > v[1]) boxes.emplace_back(v[0], v[1], v[2] - v[0], v[3] - v[1]);
    }
    return boxes;
}

// FaceLocator's head box around an eye midpoint (pixels).
cv::Rect2f headBox(float midX, float midY, float eye, cv::Size image) {
    const float w = static_cast<float>(image.width), h = static_cast<float>(image.height);
    const float l = std::clamp((midX - 1.2f * eye) / w, 0.f, 1.f), r = std::clamp((midX + 1.2f * eye) / w, 0.f, 1.f);
    const float t = std::clamp((midY - 1.3f * eye) / h, 0.f, 1.f), b = std::clamp((midY + 1.9f * eye) / h, 0.f, 1.f);
    return {l, t, r - l, b - t};
}

struct CaptureNote {
    bool found = false;
    float strength = 1.f;
    std::vector<cv::Rect2f> faces;
    std::vector<float> focus;  // a held tap {x, y}, normalized; empty if none
    long deviceMs = -1;  // only on the phone's blurred result
    // The viewfinder's live blur before the shot (PortraitFaceAnalyzer.timingNote): ms per
    // overlay, between overlays, and behind the camera (-1 unknown). Empty if not recorded.
    std::vector<float> live;
};

// The note is plain ASCII inside the EXIF block at the start of the file.
CaptureNote readCaptureNote(const std::string& path) {
    CaptureNote note;
    std::ifstream in(path, std::ios::binary);
    std::string head(1 << 20, '\0');
    in.read(head.data(), static_cast<std::streamsize>(head.size()));
    head.resize(static_cast<size_t>(in.gcount()));
    const std::string key = "portrait:v1;";
    const size_t start = head.find(key);
    if (start == std::string::npos) return note;
    size_t end = start + key.size();
    const std::string allowed = ".,;=|-";
    while (end < head.size() && (std::isalnum(static_cast<unsigned char>(head[end])) ||
                                 allowed.find(head[end]) != std::string::npos)) {
        ++end;
    }
    note.found = true;
    try {
        for (const auto& field : split(head.substr(start + key.size(), end - start - key.size()), ';')) {
            const size_t eq = field.find('=');
            if (eq == std::string::npos) continue;
            const std::string name = field.substr(0, eq), value = field.substr(eq + 1);
            if (name == "strength") note.strength = std::stof(value);
            if (name == "faces") note.faces = parseBoxes(value);
            if (name == "focus") note.focus = floats(value);
            if (name == "ms") note.deviceMs = std::stol(value);
            if (name == "live") note.live = floats(value);
        }
    } catch (const std::exception&) {
        note.found = false;
    }
    return note;
}

// Frontal faces from OpenCV's Haar cascade, as FaceLocator-style head boxes: largest first,
// at most 5, none under 45% of the largest (FaceLocator's rules).
std::vector<cv::Rect2f> estimateFaces(const cv::Mat& bgr) {
    cv::CascadeClassifier cascade;
    std::vector<std::string> paths;
    if (const char* env = std::getenv("PORTRAIT_HAAR")) paths.emplace_back(env);
    for (const char* dir : {"/usr/share/opencv4/haarcascades/", "/usr/local/share/opencv4/haarcascades/",
                            "/opt/homebrew/share/opencv4/haarcascades/"}) {
        paths.push_back(std::string(dir) + "haarcascade_frontalface_alt2.xml");
    }
    for (const auto& p : paths) {
        if (std::ifstream(p).good() && cascade.load(p)) break;
    }
    if (cascade.empty()) {
        std::fprintf(stderr, "  no Haar cascade found (set PORTRAIT_HAAR to haarcascade_frontalface_alt2.xml)\n");
        return {};
    }
    const double scale = std::min(1.0, 960.0 / std::max(bgr.cols, bgr.rows));
    cv::Mat gray;
    cv::resize(bgr, gray, cv::Size(), scale, scale, cv::INTER_AREA);
    cv::cvtColor(gray, gray, cv::COLOR_BGR2GRAY);
    cv::equalizeHist(gray, gray);
    std::vector<cv::Rect> found;
    cascade.detectMultiScale(gray, found, 1.1, 5, 0, cv::Size(40, 40));
    std::sort(found.begin(), found.end(), [](const cv::Rect& a, const cv::Rect& b) { return a.width > b.width; });
    std::vector<cv::Rect2f> boxes;
    for (const auto& f : found) {
        if (boxes.size() == 5 || f.width < 0.45 * found[0].width) break;
        // The cascade's square spans about brow to chin: eyes ~39% down, ~39% of its width apart.
        const float eye = 0.39f * f.width;
        boxes.push_back(headBox(f.x + f.width / 2.f, f.y + 0.39f * f.height, eye, gray.size()));
    }
    return boxes;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::fprintf(stderr,
                     "usage: portrait_photo <in.jpg> <outPrefix> [--strength s] [--no-faces]\n"
                     "                      [--faces l,t,r,b[|l,t,r,b...]] [--eyes midX,midY,distance]...\n"
                     "                      [--no-model] [--model file.onnx] [--no-depth] [--depth-model file.onnx]\n"
                     "                      [--focus x,y]\n");
        return 2;
    }
    const std::string input = argv[1], out = argv[2];
    const std::string name = input.substr(input.find_last_of('/') + 1);
    const cv::Mat bgr = cv::imread(input, cv::IMREAD_COLOR);
    if (bgr.empty()) {
        std::fprintf(stderr, "%s: cannot read image\n", name.c_str());
        return 1;
    }

    const CaptureNote note = readCaptureNote(input);
    if (note.deviceMs >= 0) {
        std::printf("%s: skipped, already blurred on the phone (%zu face(s), %ld ms there)\n", name.c_str(),
                    note.faces.size(), note.deviceMs);
        if (note.live.size() >= 3) {
            std::printf("  live blur before the shot: %.0f ms per overlay, one every %.0f ms, %.0f ms behind the camera",
                        note.live[0], note.live[1], note.live[2]);
            if (note.live.size() >= 4) std::printf(", picture moving (blur hidden) in %.0f%% of frames", note.live[3]);
            std::printf("\n");
        }
        return 0;
    }

    float strength = note.found ? note.strength : 1.f;
    std::vector<float> focus = note.focus;
    std::vector<cv::Rect2f> faces;
    std::string source;
    std::string modelFile = PORTRAIT_MODEL_FILE;
    std::string depthModelFile = PORTRAIT_DEPTH_MODEL_FILE;
    try {
        for (int i = 3; i < argc; ++i) {
            const std::string arg = argv[i];
            if (arg == "--no-faces") {
                source = "command line";
            } else if (arg == "--no-model") {
                modelFile.clear();
            } else if (i + 1 < argc && arg == "--model") {
                modelFile = argv[++i];
            } else if (arg == "--no-depth") {
                depthModelFile.clear();
            } else if (i + 1 < argc && arg == "--depth-model") {
                depthModelFile = argv[++i];
            } else if (i + 1 < argc && arg == "--strength") {
                strength = std::stof(argv[++i]);
            } else if (i + 1 < argc && arg == "--focus") {
                focus = floats(argv[++i]);
                if (focus.size() != 2) throw std::invalid_argument("--focus");
            } else if (i + 1 < argc && arg == "--faces") {
                for (const auto& f : parseBoxes(argv[++i])) faces.push_back(f);
                source = "command line";
            } else if (i + 1 < argc && arg == "--eyes") {
                const auto v = floats(argv[++i]);
                if (v.size() != 3) throw std::invalid_argument("--eyes");
                faces.push_back(headBox(v[0], v[1], v[2], bgr.size()));
                source = "command line";
            } else {
                throw std::invalid_argument(arg);
            }
        }
    } catch (const std::exception&) {
        std::fprintf(stderr, "%s: bad arguments\n", name.c_str());
        return 2;
    }
    if (source.empty() && note.found) {
        faces = note.faces;
        source = "phone";
    }
    if (source.empty()) {
        faces = estimateFaces(bgr);
        source = "host estimate";
    }

    // The models as the app loads them: from memory, which is released (and scribbled over
    // here) right after loading, as the app's buffer may be.
    const auto loadModel = [&name](const std::string& file, bool (*load)(const char*, size_t)) {
        std::ifstream in(file, std::ios::binary);
        std::string bytes((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        const bool ok = load(bytes.data(), bytes.size());
        std::fill(bytes.begin(), bytes.end(), '\x5a');
        if (!ok) std::fprintf(stderr, "%s: cannot load the model %s\n", name.c_str(), file.c_str());
        return ok;
    };
    if (!modelFile.empty() && !loadModel(modelFile, portrait::loadSegmentationModel)) return 1;
    // Both the photo's and the viewfinder's depth session, as the app loads them.
    if (!depthModelFile.empty() && !loadModel(depthModelFile, portrait::loadDepthModel)) return 1;

    cv::Mat rgba;
    cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);

    // The live preview, as PortraitFaceAnalyzer makes it: a 512 px frame, its overlay drawn
    // over the frame (here over the same small frame, enlarged for viewing).
    if (portrait::segmentationModelLoaded()) {
        const double s = 512.0 / std::max(rgba.cols, rgba.rows);
        cv::Mat small;
        cv::resize(rgba, small, cv::Size(), s, s, cv::INTER_AREA);
        // The grading the app refreshes about once a second on another thread (here from
        // this same frame): how far the background is from the people. Empty = uniform blur.
        // Without a face the app also takes what the photo would keep sharp from that depth run
        // (the depth thread gets a 256 px copy) and uses it in place of the person network.
        cv::Mat farness, depthSubject;
        {
            cv::Mat depthFrame;
            const double d = 256.0 / std::max(small.cols, small.rows);
            cv::resize(small, depthFrame, cv::Size(), d, d, cv::INTER_AREA);
            const cv::Mat depthProb = portrait::personProbability(depthFrame);
            const cv::Mat disparity = portrait::previewDisparity(depthFrame);
            if (!depthProb.empty() && !disparity.empty()) {
                portrait::PreviewFocus focus;  // a first depth run: no earlier focus to keep
                depthSubject = portrait::previewSubject(depthFrame, depthProb, disparity, faces, &focus);
                farness = portrait::previewFarness(depthSubject.empty() ? depthProb : depthSubject, disparity,
                                                   depthFrame.size(), depthSubject.empty() ? nullptr : &focus);
            }
        }
        const auto p0 = std::chrono::steady_clock::now();
        const cv::Mat prob = depthSubject.empty() ? portrait::personProbability(small) : depthSubject;
        cv::Mat overlay(small.size(), CV_8UC4);
        if (!prob.empty()) {
            portrait::renderPreviewOverlay(small, prob, strength, overlay, &farness, !depthSubject.empty());
            const auto pms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - p0).count();
            cv::Mat shown(small.size(), CV_8UC3);
            for (int r = 0; r < small.rows; ++r) {
                const auto* src = small.ptr<cv::Vec4b>(r);
                const auto* ov = overlay.ptr<cv::Vec4b>(r);
                auto* dst = shown.ptr<cv::Vec3b>(r);
                for (int x = 0; x < small.cols; ++x) {
                    const int keep = 255 - ov[x][3];  // premultiplied "source over"
                    for (int k = 0; k < 3; ++k) {
                        dst[x][2 - k] = cv::saturate_cast<uint8_t>(ov[x][k] + src[x][k] * keep / 255);
                    }
                }
            }
            cv::resize(shown, shown, cv::Size(), 2, 2, cv::INTER_LINEAR);
            cv::imwrite(out + "_preview.jpg", shown, {cv::IMWRITE_JPEG_QUALITY, 88});
            std::printf("%s: live preview frame %dx%d in %lld ms on this machine, %s blur, %s\n", name.c_str(),
                        small.cols, small.rows, static_cast<long long>(pms), farness.empty() ? "uniform" : "graded",
                        depthSubject.empty() ? "people network" : "subject by depth");
        }
    }

    portrait::Stats stats;
    cv::Mat alpha, disparity;
    const auto t0 = std::chrono::steady_clock::now();
    try {
        const cv::Mat subjectProb = portrait::personProbability(rgba);  // empty without a model
        disparity = portrait::relativeDisparity(rgba);                  // likewise
        if (!subjectProb.empty()) {
            // How sure the network is of the people it marks: a real person reads close to 1
            // throughout, something it only takes for a person does not.
            const cv::Mat marked = subjectProb > 0.5;
            std::printf("%s: person network marks %.0f%% of the frame, mean probability %.2f there, %.0f%% of it above 0.9\n",
                        name.c_str(), 100.0 * cv::countNonZero(marked) / static_cast<double>(marked.total()),
                        cv::mean(subjectProb, marked)[0],
                        100.0 * cv::countNonZero(subjectProb > 0.9) / std::max(1, cv::countNonZero(marked)));
        }
        const cv::Point2f focusPoint(focus.size() == 2 ? focus[0] : 0.f, focus.size() == 2 ? focus[1] : 0.f);
        if (focus.size() == 2) std::printf("%s: tap held at %.3f,%.3f\n", name.c_str(), focus[0], focus[1]);
        portrait::renderBokeh(rgba, faces, strength, &stats, &alpha, &subjectProb, &disparity,
                              focus.size() == 2 ? &focusPoint : nullptr);
    } catch (const cv::Exception& e) {
        std::fprintf(stderr, "%s: pipeline failed: %s\n", name.c_str(), e.what());
        return 1;
    }
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    std::printf("%s: %dx%d, %zu face(s) from %s, %s mask, %s blur, strength %.2f, %lld ms on this machine, "
                "%.0f%% kept sharp\n",
                name.c_str(), bgr.cols, bgr.rows, faces.size(), source.c_str(),
                stats.network ? (stats.byDepth ? "network + depth" : "network") : stats.byDepth ? "depth" : "GrabCut",
                stats.graded ? "graded" : "uniform",
                strength, static_cast<long long>(ms), stats.subjectArea * 100.0);
    if (stats.trimmed) {
        std::printf("%s: parts of the person mask far behind the faces were dropped\n", name.c_str());
    }
    if (stats.facesIgnored) {
        std::printf("%s: the person network does not mark the face, so it was ignored (no person's)\n",
                    name.c_str());
    }
    if (stats.networkDepthAgreement >= 0) {
        std::printf("%s: no face; the network's person and the depth of field agree on %.0f%% of their area\n",
                    name.c_str(), stats.networkDepthAgreement * 100.0);
    }

    cv::Mat result;
    cv::cvtColor(rgba, result, cv::COLOR_RGBA2BGR);
    cv::imwrite(out + "_result.jpg", result, {cv::IMWRITE_JPEG_QUALITY, 92});
    cv::imwrite(out + "_alpha.png", alpha);

    // Sheet at matte resolution: input | kept-sharp area tinted red + head boxes | result.
    cv::Mat inSmall, outSmall;
    cv::resize(bgr, inSmall, alpha.size(), 0, 0, cv::INTER_AREA);
    cv::resize(result, outSmall, alpha.size(), 0, 0, cv::INTER_AREA);
    cv::Mat weight;
    cv::cvtColor(alpha, weight, cv::COLOR_GRAY2BGR);
    weight.convertTo(weight, CV_32FC3, 0.45 / 255.0);
    cv::Mat base;
    inSmall.convertTo(base, CV_32FC3);
    const cv::Mat red(alpha.size(), CV_32FC3, cv::Scalar(0, 0, 255));
    cv::Mat overlay = base.mul(cv::Scalar::all(1.0) - weight) + red.mul(weight);
    overlay.convertTo(overlay, CV_8UC3);
    for (const auto& f : faces) {
        cv::rectangle(overlay,
                      cv::Rect(cvRound(f.x * alpha.cols), cvRound(f.y * alpha.rows), cvRound(f.width * alpha.cols),
                               cvRound(f.height * alpha.rows)),
                      cv::Scalar(0, 255, 0), 2);
    }
    std::vector<cv::Mat> panels{inSmall, overlay};
    if (!disparity.empty()) {
        // The depth network's relative inverse depth, stretched to this photo's range: near = bright.
        cv::Mat depth8, depthBgr;
        cv::normalize(disparity, depth8, 0, 255, cv::NORM_MINMAX, CV_8U);
        cv::resize(depth8, depth8, alpha.size(), 0, 0, cv::INTER_LINEAR);
        cv::cvtColor(depth8, depthBgr, cv::COLOR_GRAY2BGR);
        panels.push_back(depthBgr);
    }
    panels.push_back(outSmall);
    cv::Mat sheet;
    cv::hconcat(panels, sheet);
    cv::imwrite(out + "_sheet.jpg", sheet, {cv::IMWRITE_JPEG_QUALITY, 88});
    return 0;
}
