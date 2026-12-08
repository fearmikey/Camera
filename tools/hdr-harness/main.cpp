// HDR fusion host harness: times the app's fast fusion (HdrFusion.cpp) against OpenCV's full
// Mertens (what the app ran before) on the same aligned bracket, and writes both results.
//
//   hdr_bench <threads> <reps> <out_prefix> <frame1.ppm> <frame2.ppm> [...]
//
// Frames are binary PPMs (P6, 8-bit RGB). Writes <out_prefix>_mertens.ppm and
// <out_prefix>_fast.ppm and prints the median timings; hdr.py compare measures the difference.
// HDR_ONLY=mertens or HDR_ONLY=fast runs just that one (to measure its peak memory).
#include "HdrFusion.hpp"

#include <opencv2/core.hpp>
#include <opencv2/core/utility.hpp>
#include <opencv2/photo.hpp>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

cv::Mat readPpm(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    std::string magic;
    int w = 0, h = 0, maxval = 0;
    in >> magic >> w >> h >> maxval;
    in.get();
    if (!in || magic != "P6" || maxval != 255 || w <= 0 || h <= 0) throw std::runtime_error("bad PPM: " + path);
    cv::Mat m(h, w, CV_8UC3);
    in.read(reinterpret_cast<char*>(m.data), static_cast<std::streamsize>(m.total() * 3));
    if (!in) throw std::runtime_error("short PPM: " + path);
    return m;
}

void writePpm(const std::string& path, const cv::Mat& rgb8) {
    std::ofstream out(path, std::ios::binary);
    out << "P6\n" << rgb8.cols << " " << rgb8.rows << "\n255\n";
    for (int y = 0; y < rgb8.rows; ++y) out.write(reinterpret_cast<const char*>(rgb8.ptr(y)), rgb8.cols * 3);
}

double ms(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

double median(std::vector<double> v) {
    std::sort(v.begin(), v.end());
    return v[v.size() / 2];
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 6) {
        std::fprintf(stderr, "usage: %s <threads> <reps> <out_prefix> <frame.ppm> <frame.ppm> [...]\n", argv[0]);
        return 2;
    }
    cv::setNumThreads(std::atoi(argv[1]));
    const int reps = std::max(1, std::atoi(argv[2]));
    const std::string prefix = argv[3];
    std::vector<cv::Mat> frames;
    for (int i = 4; i < argc; ++i) frames.push_back(readPpm(argv[i]));

    // The app aligns first; alignment is the same before and after, so time it once.
    auto t0 = std::chrono::steady_clock::now();
    hdr::alignToMiddle(frames);
    const double alignMs = ms(t0);

    const char* only = std::getenv("HDR_ONLY");
    const bool runMertens = only == nullptr || std::string(only) == "mertens";
    const bool runFast = only == nullptr || std::string(only) == "fast";
    std::vector<double> mertensMs{0.0}, fastMs{0.0};
    if (runMertens) mertensMs.clear();
    if (runFast) fastMs.clear();
    cv::Mat mertens, fast;
    for (int r = 0; r < reps; ++r) {
        if (runMertens) {
            t0 = std::chrono::steady_clock::now();
            cv::createMergeMertens(1.0f, 1.0f, 1.0f)->process(frames, mertens);
            mertensMs.push_back(ms(t0));
        }
        if (runFast) {
            t0 = std::chrono::steady_clock::now();
            fast = hdr::fuseFast(frames);
            fastMs.push_back(ms(t0));
        }
    }
    cv::Mat out8;
    if (runMertens) {
        mertens.convertTo(out8, CV_8UC3, 255.0);
        writePpm(prefix + "_mertens.ppm", out8);
    }
    if (runFast) {
        fast.convertTo(out8, CV_8UC3, 255.0);
        writePpm(prefix + "_fast.ppm", out8);
    }

    const double m = median(mertensMs), f = median(fastMs);
    std::printf("%d frames %dx%d, %s threads, %d reps: align %.0f ms", static_cast<int>(frames.size()), frames[0].cols,
                frames[0].rows, argv[1], reps, alignMs);
    if (runMertens) std::printf("; Mertens %.0f ms", m);
    if (runFast) std::printf("; fast %.0f ms", f);
    if (runMertens && runFast) std::printf("; %.2fx", m / f);
    std::printf("\n");
    return 0;
}
