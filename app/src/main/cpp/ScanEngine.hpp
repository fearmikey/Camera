// Scan mode's document work, built only on OpenCV core/imgproc so it can be compiled and
// tested on a desktop host as well as in the app (see vision_jni.cpp): finding a page's
// outline, flattening it (perspective correction) and the clean "scanned" look.
// Adapted from @theogatsios's fork (github.com/theogatsios/Camera, GPL-3.0-or-later).
#pragma once

#include <opencv2/core.hpp>

#include <array>

namespace scan {

// Looks of a finished page; values match ScanFilter.nativeMode in Kotlin.
enum Mode { ORIGINAL = 0, ENHANCED = 1, GRAYSCALE = 2, BLACK_WHITE = 3 };

// Finds the largest document-like quadrilateral (a page, a receipt, a card) in an RGBA
// (CV_8UC4) frame covering at least [minArea] of it. Corners come back normalized to the
// frame (0..1) in the order top-left, top-right, bottom-right, bottom-left.
bool detectDocument(const cv::Mat& rgba, std::array<cv::Point2f, 4>& out, double minArea = 0.12);

// Flattens the quad [cornersPx] (TL TR BR BL, pixels of [src]) of an RGBA image into [dst],
// which must already have the page size and type CV_8UC4.
void warpDocument(const cv::Mat& src, const std::array<cv::Point2f, 4>& cornersPx, cv::Mat& dst);

// The "scanned" look, in place on RGBA (Mode). ENHANCED: evenly white paper, true colors,
// deeper ink. GRAYSCALE: the same in gray. BLACK_WHITE: crisp ink on white with soft edges.
void applyLook(cv::Mat& rgba, int mode);

}  // namespace scan
