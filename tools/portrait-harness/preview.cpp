// What the viewfinder's live blur would keep sharp without a face, frame after frame, against
// what the photo keeps sharp: the app finds the viewfinder's subject anew in every depth run
// (PortraitFaceAnalyzer's depth thread: a 256 px copy of the frame, the 266 px depth session,
// portrait::previewSubject), the photo's once from the full picture (portrait::renderBokeh).
// This simulates a hand-held viewfinder from one photo (each frame a crop shifted by a little
// hand shake, with its own sensor noise and a slightly different exposure), runs the app's
// preview code on every frame and reports how much of the frame each keeps sharp and how well
// that matches the photo's subject (intersection over union). A subject that changes from
// frame to frame here flickers in the viewfinder; one that differs from the photo's shows a
// blur the photo will not have.
//
// usage: portrait_preview <in.jpg> <outPrefix> [frames] [--no-memory]
// Faces are never passed: this is the faceless case (pets, things). Each frame gets the focus
// of the one before, as in the app (portrait::PreviewFocus); --no-memory finds every frame's
// subject afresh, which shows how much that memory steadies. Writes <outPrefix>_frames.jpg:
// the photo's subject, then each frame's, tinted red.
#include "PortraitDepthNet.hpp"
#include "PortraitEngine.hpp"
#include "PortraitSegNet.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

namespace {

constexpr int kDepthFrameSide = 256;  // PortraitFaceAnalyzer.DEPTH_MAX_SIDE
constexpr double kShake = 0.015;      // each frame's shift, up to this share of the frame either way
constexpr double kNoiseSigma = 2.0;   // gray levels
constexpr double kGainSpread = 0.03;  // exposure differing by up to this share

bool loadModel(const std::string& file, bool (*load)(const char*, size_t)) {
    std::ifstream in(file, std::ios::binary);
    const std::string bytes((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    return load(bytes.data(), bytes.size());
}

// `rgba` with the 0/255 `mask` (any size) tinted red, as BGR.
cv::Mat tinted(const cv::Mat& rgba, const cv::Mat& mask) {
    cv::Mat bgr, m;
    cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
    cv::resize(mask, m, bgr.size(), 0, 0, cv::INTER_NEAREST);
    cv::Mat red(bgr.size(), CV_8UC3, cv::Scalar(0, 0, 255)), mixed;
    cv::addWeighted(bgr, 0.55, red, 0.45, 0, mixed);
    mixed.copyTo(bgr, m);
    return bgr;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "usage: portrait_preview <in.jpg> <outPrefix> [frames] [--no-memory]\n");
        return 2;
    }
    const std::string input = argv[1], out = argv[2];
    int frames = 8;
    bool remember = true;
    for (int i = 3; i < argc; ++i) {
        if (std::string(argv[i]) == "--no-memory") remember = false;
        else frames = std::max(2, std::atoi(argv[i]));
    }
    const std::string name = input.substr(input.find_last_of('/') + 1);
    const cv::Mat bgr = cv::imread(input, cv::IMREAD_COLOR);
    if (bgr.empty()) {
        std::fprintf(stderr, "%s: cannot read image\n", name.c_str());
        return 1;
    }
    if (!loadModel(PORTRAIT_MODEL_FILE, portrait::loadSegmentationModel) ||
        !loadModel(PORTRAIT_DEPTH_MODEL_FILE, portrait::loadDepthModel)) {
        std::fprintf(stderr, "%s: cannot load the models\n", name.c_str());
        return 1;
    }
    cv::Mat rgba;
    cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);

    try {
        // The photo's subject.
        portrait::Stats stats;
        cv::Mat alpha;
        {
            cv::Mat work = rgba.clone();
            const cv::Mat prob = portrait::personProbability(rgba);
            const cv::Mat disparity = portrait::relativeDisparity(rgba);
            portrait::renderBokeh(work, {}, 1.f, &stats, &alpha, &prob, &disparity);
        }

        const int w = rgba.cols, h = rgba.rows;
        const int mx = cvRound(w * 2 * kShake), my = cvRound(h * 2 * kShake);
        const cv::Size crop(w - 2 * mx, h - 2 * my);
        const double scale = kDepthFrameSide / static_cast<double>(std::max(crop.width, crop.height));
        const double toAlpha = alpha.cols / static_cast<double>(w);
        cv::RNG rng(0x5eed);
        std::vector<cv::Mat> panels;
        std::vector<double> shares, matches;
        std::vector<float> levels;
        std::vector<portrait::PreviewChoice> choices;
        int none = 0;
        portrait::PreviewFocus memory;
        for (int i = 0; i < frames; ++i) {
            // The first frame is the photo's own view: no shift, no noise.
            const int dx = i == 0 ? 0 : cvRound(rng.uniform(-kShake, kShake) * w);
            const int dy = i == 0 ? 0 : cvRound(rng.uniform(-kShake, kShake) * h);
            const cv::Rect view(mx + dx, my + dy, crop.width, crop.height);
            cv::Mat frame;
            cv::resize(rgba(view), frame, cv::Size(), scale, scale, cv::INTER_AREA);
            if (i > 0) {
                cv::Mat noise(frame.size(), CV_16SC4);
                rng.fill(noise, cv::RNG::NORMAL, 0.0, kNoiseSigma);
                frame.convertTo(frame, CV_8U, 1.0 + rng.uniform(-kGainSpread, kGainSpread));
                cv::add(frame, noise, frame, cv::noArray(), CV_8UC4);
            }
            const cv::Mat prob = portrait::personProbability(frame);
            const cv::Mat disparity = portrait::previewDisparity(frame);
            // As the app's depth thread: each run gets the focus of the one before.
            portrait::PreviewFocus focus = remember ? memory : portrait::PreviewFocus{};
            portrait::PreviewChoice choice;
            const cv::Mat subject = portrait::previewSubject(frame, prob, disparity, {}, &focus, &choice);
            memory = focus;
            levels.push_back(focus.level);
            choices.push_back(choice);

            // The photo's subject in this frame's view.
            const cv::Rect inAlpha = cv::Rect(cvRound(view.x * toAlpha), cvRound(view.y * toAlpha),
                                              cvRound(view.width * toAlpha), cvRound(view.height * toAlpha)) &
                                     cv::Rect(0, 0, alpha.cols, alpha.rows);
            cv::Mat photo;
            cv::resize(alpha(inAlpha), photo, frame.size(), 0, 0, cv::INTER_AREA);
            photo = photo > 127;
            if (i == 0) panels.push_back(tinted(frame, photo));

            cv::Mat kept = cv::Mat::zeros(frame.size(), CV_8U);
            if (subject.empty()) {
                ++none;
            } else {
                cv::Mat s;
                cv::resize(subject, s, frame.size(), 0, 0, cv::INTER_LINEAR);
                kept = s > 0.5;
            }
            const double both = cv::countNonZero(kept & photo), either = cv::countNonZero(kept | photo);
            shares.push_back(100.0 * cv::countNonZero(kept) / static_cast<double>(kept.total()));
            matches.push_back(either > 0 ? 100.0 * both / either : 100.0);
            panels.push_back(tinted(frame, kept));
        }

        const auto [shareLo, shareHi] = std::minmax_element(shares.begin(), shares.end());
        const auto [matchLo, matchHi] = std::minmax_element(matches.begin(), matches.end());
        double matchSum = 0;
        for (const double m : matches) matchSum += m;
        std::printf("%s: photo keeps %.0f%% sharp (%s); %d viewfinder frames keep %.0f..%.0f%%, matching the photo's "
                    "subject by %.0f..%.0f%% (mean %.0f%%), %d without a subject\n",
                    name.c_str(), stats.subjectArea * 100.0,
                    stats.network ? (stats.byDepth ? "network + depth" : "network") : stats.byDepth ? "depth" : "GrabCut",
                    frames, *shareLo, *shareHi, *matchLo, *matchHi, matchSum / frames, none);
        std::printf("%s:   per frame kept/match:", name.c_str());
        for (int i = 0; i < frames; ++i) std::printf(" %.0f/%.0f", shares[static_cast<size_t>(i)], matches[static_cast<size_t>(i)]);
        std::printf("\n");
        // Where each frame put the focus between the far (0) and the near end (100) of its depth.
        std::printf("%s:   per frame focus:", name.c_str());
        for (const float level : levels) {
            if (level < 0) std::printf(" -");
            else std::printf(" %.0f", level * 100.0);
        }
        std::printf("\n");
        // The vote's best other distance and its score in percent of the winner's (100 = a
        // tie: the next frame may choose the other thing); n = the network's guess was taken.
        std::printf("%s:   per frame rival@score:", name.c_str());
        for (const auto& c : choices) {
            if (c.vote < 0) std::fputs(c.network ? " n" : " -", stdout);
            else std::printf(" %.0f@%.0f%s", c.rival * 100.0, c.rivalScore * 100.0, c.network ? "n" : "");
        }
        std::printf("\n");

        cv::Mat sheet;
        cv::hconcat(panels, sheet);
        cv::imwrite(out + "_frames.jpg", sheet, {cv::IMWRITE_JPEG_QUALITY, 85});
    } catch (const cv::Exception& e) {
        std::fprintf(stderr, "%s: failed: %s\n", name.c_str(), e.what());
        return 1;
    }
    return 0;
}
