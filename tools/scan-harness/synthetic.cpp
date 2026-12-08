// Scan mode host test (ScanEngine.cpp): renders document photos with known corners (a page of
// "text" on a textured table, seen at an angle, under uneven light with a shadow and sensor
// noise), runs the app's detection, flattening and looks on them, and fails when
//   - the outline is missed or a corner is off by more than 2% of the frame,
//   - the flattened page isn't upright and rectangular (its corners not where the page is),
//   - the Auto look leaves the paper uneven or gray, or the ink washed out,
//   - Black & white leaves gray paper or gray ink.
// Writes <out>_<scene>_{photo,auto,bw}.ppm to look at (run.sh turns them into PNGs).
//
// Usage: scan_synthetic <out prefix>
#include "ScanEngine.hpp"

#include <opencv2/imgproc.hpp>

#include <cmath>
#include <cstdio>
#include <string>
#include <vector>

namespace {

struct Scene {
    const char* name;
    std::array<cv::Point2f, 4> corners;  // TL TR BR BL, normalized
    double shadow;                       // 0 = none, 1 = dark band across the page
    unsigned seed;
};

/** A white A4-ish page (RGB) with lines of "words", a heading and a gray picture block. */
cv::Mat makePage(cv::RNG& rng) {
    cv::Mat page(1400, 1000, CV_8UC3, cv::Scalar(240, 244, 246));
    cv::putText(page, "QUARTERLY REPORT", {90, 150}, cv::FONT_HERSHEY_DUPLEX, 2.0, cv::Scalar(20, 20, 20), 4, cv::LINE_AA);
    for (int y = 240; y < 1300; y += 46) {
        if (y > 640 && y < 900) continue;  // the picture
        int x = 90;
        while (x < 880) {
            const int w = rng.uniform(40, 150);
            if (x + w > 910) break;
            cv::rectangle(page, {x, y - 18}, {x + w, y}, cv::Scalar(30, 30, 35), cv::FILLED, cv::LINE_AA);
            x += w + rng.uniform(14, 26);
        }
    }
    cv::rectangle(page, {90, 660}, {600, 880}, cv::Scalar(170, 120, 80), cv::FILLED);
    return page;
}

/** Table: wood-ish brown with grain and a light gradient. */
cv::Mat makeTable(cv::Size size, cv::RNG& rng) {
    cv::Mat table(size, CV_8UC3);
    for (int y = 0; y < size.height; ++y) {
        const double grain = 12 * std::sin(y * 0.05 + rng.uniform(0.0, 0.2));
        for (int x = 0; x < size.width; ++x) {
            const double g = 0.85 + 0.25 * x / size.width;
            table.at<cv::Vec3b>(y, x) = cv::Vec3b(
                cv::saturate_cast<uchar>((140 + grain) * g), cv::saturate_cast<uchar>((105 + grain) * g),
                cv::saturate_cast<uchar>((70 + grain) * g));
        }
    }
    return table;
}

/** The page photographed: warped onto the table at [corners], lit unevenly, with noise. */
cv::Mat photograph(const cv::Mat& page, const Scene& s, cv::Size size, cv::RNG& rng) {
    cv::Mat photo = makeTable(size, rng);
    const cv::Point2f from[4] = {{0, 0}, {static_cast<float>(page.cols), 0},
                                 {static_cast<float>(page.cols), static_cast<float>(page.rows)},
                                 {0, static_cast<float>(page.rows)}};
    cv::Point2f to[4];
    for (int i = 0; i < 4; ++i) to[i] = {s.corners[i].x * size.width, s.corners[i].y * size.height};
    cv::Mat warped, mask;
    cv::warpPerspective(page, warped, cv::getPerspectiveTransform(from, to), size, cv::INTER_LINEAR);
    cv::warpPerspective(cv::Mat(page.size(), CV_8U, cv::Scalar(255)), mask, cv::getPerspectiveTransform(from, to), size);
    warped.copyTo(photo, mask);

    // Light: brighter at the top left, a warm tint, and optionally a soft shadow band.
    cv::Mat f;
    photo.convertTo(f, CV_32FC3, 1.0 / 255.0);
    for (int y = 0; y < size.height; ++y) {
        auto* p = f.ptr<cv::Vec3f>(y);
        for (int x = 0; x < size.width; ++x) {
            double light = 1.0 - 0.35 * (0.6 * x / size.width + 0.4 * y / size.height);
            const double band = std::exp(-std::pow((x - 0.55 * size.width) / (0.08 * size.width), 2));
            light *= 1.0 - 0.45 * s.shadow * band;
            p[x] = cv::Vec3f(static_cast<float>(p[x][0] * light * 1.04), static_cast<float>(p[x][1] * light),
                             static_cast<float>(p[x][2] * light * 0.92));
        }
    }
    cv::Mat noise(f.size(), CV_32FC3);
    rng.fill(noise, cv::RNG::NORMAL, 0.0, 0.015);
    f += noise;
    f.convertTo(photo, CV_8UC3, 255.0);
    return photo;
}

/** Binary PPM of an RGB image (OpenCV's imgcodecs isn't needed this way). */
void writePpm(const std::string& path, const cv::Mat& rgb) {
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) return;
    std::fprintf(f, "P6\n%d %d\n255\n", rgb.cols, rgb.rows);
    for (int y = 0; y < rgb.rows; ++y) std::fwrite(rgb.ptr(y), 1, static_cast<size_t>(rgb.cols) * 3, f);
    std::fclose(f);
}

bool check(bool ok, const char* what, double value, int& failures) {
    std::printf("  %-48s %8.3f  %s\n", what, value, ok ? "ok" : "FAIL");
    if (!ok) ++failures;
    return ok;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <out prefix>\n", argv[0]);
        return 2;
    }
    const std::string out = argv[1];
    const cv::Size size(1600, 1200);
    const Scene scenes[] = {
        {"tilted", {{{0.28f, 0.10f}, {0.74f, 0.14f}, {0.80f, 0.92f}, {0.20f, 0.86f}}}, 0.0, 1},
        {"shadow", {{{0.22f, 0.16f}, {0.70f, 0.08f}, {0.78f, 0.88f}, {0.26f, 0.95f}}}, 1.0, 2},
        {"small", {{{0.34f, 0.26f}, {0.66f, 0.29f}, {0.68f, 0.74f}, {0.32f, 0.72f}}}, 0.3, 3},
    };
    int failures = 0;
    for (const Scene& s : scenes) {
        cv::RNG rng(s.seed);
        const cv::Mat page = makePage(rng);
        const cv::Mat photoRgb = photograph(page, s, size, rng);
        cv::Mat rgba;
        cv::cvtColor(photoRgb, rgba, cv::COLOR_RGB2RGBA);
        writePpm(out + "_" + s.name + "_photo.ppm", photoRgb);
        std::printf("%s\n", s.name);

        std::array<cv::Point2f, 4> found{};
        if (!check(scan::detectDocument(rgba, found), "outline found", 1, failures)) continue;
        double worst = 0;
        for (int i = 0; i < 4; ++i) worst = std::max(worst, static_cast<double>(cv::norm(found[i] - s.corners[i])));
        check(worst < 0.02, "worst corner error (fraction of frame)", worst, failures);

        // Flatten at the page's own aspect (as DocumentQuad.pageSize does) and apply the looks.
        std::array<cv::Point2f, 4> px{};
        for (int i = 0; i < 4; ++i) px[i] = {found[i].x * size.width, found[i].y * size.height};
        const double w = std::max(cv::norm(px[0] - px[1]), cv::norm(px[3] - px[2]));
        const double h = std::max(cv::norm(px[0] - px[3]), cv::norm(px[1] - px[2]));
        cv::Mat flat(static_cast<int>(h), static_cast<int>(w), CV_8UC4);
        scan::warpDocument(rgba, px, flat);
        // Upright and rectangular: the heading's ink is in the top band, the margins are paper.
        cv::Mat gray;
        cv::cvtColor(flat, gray, cv::COLOR_RGBA2GRAY);
        const double topInk = cv::mean(gray(cv::Rect(0, 0, gray.cols, gray.rows / 10)))[0];
        const double leftMargin = cv::mean(gray(cv::Rect(0, gray.rows / 5, gray.cols / 20, gray.rows / 2)))[0];
        const double table = cv::mean(cv::Mat(photoRgb, cv::Rect(5, 5, 40, 40)))[0];
        check(leftMargin > table + 25, "left margin brighter than the table", leftMargin - table, failures);
        check(topInk < leftMargin - 5, "heading ink at the top (upright)", leftMargin - topInk, failures);

        cv::Mat autoLook = flat.clone();
        scan::applyLook(autoLook, scan::ENHANCED);
        cv::Mat autoGray;
        cv::cvtColor(autoLook, autoGray, cv::COLOR_RGBA2GRAY);
        // Paper samples: the right margin top to bottom (it crosses the light gradient and shadow).
        cv::Mat margin = autoGray(cv::Rect(gray.cols * 93 / 100, gray.rows / 10, gray.cols / 20, gray.rows * 8 / 10));
        cv::Scalar mean, stddev;
        cv::meanStdDev(margin, mean, stddev);
        check(mean[0] > 225, "Auto: paper brightness (0-255)", mean[0], failures);
        check(stddev[0] < 8, "Auto: paper unevenness (std dev)", stddev[0], failures);
        cv::Mat before = gray(cv::Rect(gray.cols * 93 / 100, gray.rows / 10, gray.cols / 20, gray.rows * 8 / 10));
        cv::Scalar mb, sb;
        cv::meanStdDev(before, mb, sb);
        std::printf("  %-48s %8.3f\n", "  (unevenness before the look)", sb[0]);
        double ink;
        cv::minMaxLoc(autoGray(cv::Rect(0, gray.rows / 5, gray.cols, gray.rows / 4)), &ink);
        check(ink < 60, "Auto: darkest ink (0-255)", ink, failures);

        cv::Mat bw = flat.clone();
        scan::applyLook(bw, scan::BLACK_WHITE);
        cv::Mat bwGray;
        cv::cvtColor(bw, bwGray, cv::COLOR_RGBA2GRAY);
        const double bwPaper = cv::mean(bwGray(cv::Rect(gray.cols * 93 / 100, gray.rows / 10, gray.cols / 20, gray.rows * 8 / 10)))[0];
        const int mid = cv::countNonZero((bwGray > 60) & (bwGray < 195));
        const double midShare = static_cast<double>(mid) / bwGray.total();
        check(bwPaper > 245, "B&W: paper brightness", bwPaper, failures);
        check(midShare < 0.03, "B&W: share of gray pixels", midShare, failures);

        cv::Mat save;
        cv::cvtColor(autoLook, save, cv::COLOR_RGBA2RGB);
        writePpm(out + "_" + s.name + "_auto.ppm", save);
        cv::cvtColor(bw, save, cv::COLOR_RGBA2RGB);
        writePpm(out + "_" + s.name + "_bw.ppm", save);
    }

    // Nothing to find: a bare table must not produce an outline.
    {
        cv::RNG rng(9);
        cv::Mat table = makeTable(size, rng), rgba;
        cv::cvtColor(table, rgba, cv::COLOR_RGB2RGBA);
        std::array<cv::Point2f, 4> found{};
        std::printf("empty table\n");
        check(!scan::detectDocument(rgba, found), "no outline on a bare table", 0, failures);
    }
    std::printf(failures ? "%d check(s) failed\n" : "all checks passed\n", failures);
    return failures ? 1 : 0;
}
