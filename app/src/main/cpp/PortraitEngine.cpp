// Portrait background blur. Host-verifiable: only needs OpenCV core + imgproc.
// See PortraitEngine.hpp for the pipeline overview.

#include "PortraitEngine.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>

namespace portrait {
namespace {

constexpr int kSegSide = 640;      // GrabCut + matte coefficients (long side)
constexpr int kMatteSide = 1280;   // matte detail resolution (long side)
constexpr int kBlurSide = 1024;    // lens blur resolution (long side)
constexpr double kRadiusFrac = 0.018;  // disc radius / blur long side at strength 1
constexpr float kGamma = 2.2f;
constexpr float kHighlightThreshold = 0.70f;  // linear luma where bloom starts
constexpr float kHighlightGain = 8.0f;        // extra energy for clipped highlights
constexpr double kMatteEps = 2e-3;            // guided filter regularizer
constexpr double kMatteBandFrac = 0.014;      // soft-edge band half-width / matte long side
constexpr double kMatteLow = 0.2;             // guided-filter output mapped to alpha 0..1
constexpr double kMatteHigh = 0.8;
constexpr double kFitFloor = 1e-3;            // R^2 of the color model -> 1 in flat windows
constexpr double kFitLow = 0.35;              // R^2 below: keep the mask; above kFitHigh: trust color
constexpr double kFitHigh = 0.75;
constexpr int kNoiseTile = 512;
constexpr double kHoleFrac = 0.004;      // GrabCut: enclosed holes below this share of the frame are subject
// Segmentation network (subjectProb): its holes are real (background seen through a bent
// arm), so only small ones are filled, including those open to the bottom edge (it misses
// bits of clothing right where the body leaves the frame, a white label say); a second blob
// counts as another person from a fifth of the main one's size; and without a face to
// confirm it, a "person" must fill some of the frame.
constexpr double kNetHoleFrac = 0.001;
constexpr double kNetKeepArea = 0.2;
constexpr double kNetMinArea = 0.03;
constexpr double kNetFaceCover = 0.5;    // share of the main face the network must have marked
// Depth-graded blur (disparity): the disc radius grows with a background pixel's distance
// from the subject, from kDepthMinBlur of the full radius at the subject's own distance to
// all of it at the far end, in kBlurLevels blurred copies blended per pixel. The floor is
// there because the estimated depth is sometimes wrong: with none, background the network
// takes for near (shelf items beside a shoulder) stays sharp as an island in the blur.
constexpr int kBlurLevels = 4;
constexpr double kDepthMinBlur = 0.35;
constexpr double kDepthFarPercentile = 0.02;  // background disparity that counts as "farthest"
constexpr double kDepthMinSpread = 0.1;       // subject-to-far range / full disparity range, at least
constexpr double kDepthBandFrac = 0.03;       // band beside the subject whose depth is taken from beyond it
// Subject by distance (subjectByDepth): with no face in the picture the segmentation network
// has nothing to confirm it, and it is a people-only network: on a rooster it marks a wing and
// a strip of ground with the confidence it has for a person. The subject is then whatever is
// at the distance in focus, as for a lens: the distance most of the middle of the frame is at
// (weighted by a Gaussian of kFocusCenterSigma of each side; the far end of the depth range
// counts kFocusNearBias as much as the near end), sharp within kFocusCore of the distance
// range around it and fading out to kFocusEdge. The network's mask is not thrown away
// untested: a dog's head or a person seen from behind it marks well. Its median distance
// is tried as the focus, and when the depth of field there covers much the same area
// (kNetDepthAgreement, intersection over union) the two are merged (mergeGuess).
constexpr double kFocusCenterSigma = 0.18;
constexpr double kFocusNearBias = 0.5;
// In that vote, a pixel standing in front of what is behind it on its row (rowStandOut) by
// kFocusStandOut of the whole depth range counts fully, one that does not (wall, ground)
// kFocusFlatWeight as much.
constexpr double kFocusStandOut = 0.15;
constexpr double kFocusFlatWeight = 0.1;
// A held tap replaces that vote: the focus is the median distance within kFocusTapFrac of the
// long side around it (CameraXProvider meters a spot of about that size).
constexpr double kFocusTapFrac = 0.025;
constexpr double kFocusJump = 6.0;        // distance changing faster than this (ranges per long side) is a jump, not a slope
constexpr double kFocusMinPiece = 0.002;  // cut-off pieces of the network's part under this share of the frame are dropped
constexpr double kFocusNearPiece = 0.35;
constexpr double kFocusFarPiece = 0.85;
constexpr double kFocusColorMatch = 0.4;
constexpr double kFocusBayFrac = 0.08;    // bays in the merged outline up to this wide (of the long side) are filled
constexpr double kFocusEaseFrac = 0.03;   // the network's part eases into the depth's fade over this share of the long side
constexpr double kFocusCore = 0.10;
constexpr double kFocusEdge = 0.25;
constexpr double kFocusKeepArea = 0.02;   // in-focus islands under this share of the largest are dropped
constexpr double kFocusBandFrac = 0.02;   // the fade starts this far (of the long side) outside the core
constexpr double kFocusMinBlur = 0.15;    // share of the radius right outside the depth of field
constexpr double kNetDepthAgreement = 0.5;
// The viewfinder's subject from one depth run to the next (previewSubject's focus). A focus
// within kFocusStayTol of the previous one, in levels (shares of the frame's depth range), is
// the same thing as before, and the bins of the vote that near it count kFocusStayGain times:
// enough to hold a choice between two things about as good against the noise of a frame, not
// enough to hold it once the other is clearly the better subject.
constexpr double kFocusStayTol = 0.08;
constexpr double kFocusStayGain = 1.5;
// The depth of field is a slab of distance, but a subject has depth of its own: a rooster's tail
// fans out behind its body and falls outside the slab (completeByDepth). What stands out from
// what is behind it on both sides of its row by kStandOut of the range (a head or a tail with
// wall left and right, unlike the ground, which has ground at its own distance beside it),
// lies between kFocusFarPiece farther and kStandNear nearer than the focus, and joins the
// subject belongs to it and stays fully sharp. The depth network's outline is good enough for
// this (Depth Anything V2 at 518 px; with MiDaS small, which rounded the outline into a blob
// and lost white feathers against a white wall, a GrabCut by color had to decide the edge,
// and that blurred white-on-white tails and thin legs once the depth was better than color).
constexpr double kStandOut = 0.25;
constexpr double kStandNear = 1.0;
// Less than kStandOut is enough for a part that continues the subject inside its outline (a
// cup seen from above: its lower third stood out by 0.21 to 0.05 of the range and was blurred).
constexpr double kContinueStandOut = 0.06;
constexpr double kContinueFull = 0.12;  // ...at full strength from this much on (see completeByDepth)
// ...but only that far behind the focus (in ranges): the cup's base was 0.3 to 0.4 behind; a door
// edge behind a dog's ear, which touches the ear without a jump and stands out a little from
// the wall, 0.6 to 0.85 (three of the owner's dog photos kept it sharp up to the top edge).
constexpr double kContinueFar = 0.5;
// People with faces (trimPeopleByDepth): the person network takes thin things radiating from
// behind a head for person (ceiling-fan blades). Its parts farther behind the farthest face
// than kPeopleTrimFar of the face-to-background range are dropped, judged by the nearest
// depth within kPeopleTrimBandFrac of the long side (the depth's soft edge along hair and
// shoulders must not eat them). A trim taking more than kPeopleTrimMax of the mask is not
// trusted (a depth error) and skipped.
constexpr double kPeopleTrimFar = 0.5;
constexpr double kPeopleTrimBandFrac = 0.01;
constexpr double kPeopleTrimMax = 0.25;
constexpr double kGrowMinArea = 0.005;    // standing-out parts smaller than this share of the frame are left alone
// Live preview overlay: person probability mapped to subject 0..1 across this range.
constexpr double kPreviewLow = 0.35;
constexpr double kPreviewHigh = 0.65;
// The preview's blur relative to the photo's. Faint on purpose (the owner's call, after
// Google's camera): the viewfinder only hints at the effect, and a faint blur that is a moment
// late or a little off the outline is far less noticeable than a strong one. A blur this
// faint needs an overlay with enough pixels (the analyzer makes it 512 px): at 256 px its
// own pixels showed as stair-stepped edges, since nothing blurred them away any more.
constexpr double kPreviewStrength = 0.3;
// The overlay's opacity is worked out at this size (long side) and enlarged.
constexpr int kPreviewMaskSide = 256;
// The overlay is drawn over a camera preview that is always a little newer than the frame it
// was made from, so a hard edge shows every bit of that delay as a cut-out beside a moving
// head. Its opacity therefore ramps up over a feather: the background share is smoothed with
// a Gaussian of this spread (relative to the frame's long side) and kPreviewFeatherLow..High
// of the result becomes opacity 0..1, which puts most of the ramp outside the subject.
constexpr double kPreviewFeatherFrac = 0.025;
constexpr double kPreviewFeatherLow = 0.3;
constexpr double kPreviewFeatherHigh = 0.95;
// Live preview grading (previewFarness): worked out at kPreviewFarnessWork px (long side),
// kept at kPreviewFarnessSide px (it is smooth), and applied by mixing two Gaussians, at
// kDepthMinBlur and at all of the preview's spread.
constexpr int kPreviewFarnessWork = 256;
constexpr int kPreviewFarnessSide = 64;
// frameMotion: a cell of the thumbnail needs this much mean gradient (gray levels per pixel)
// to say anything, and a mean frame difference above this many times the mean gradient
// counts as a jump of about that many pixels.
constexpr double kMotionMinContrast = 1.0;
constexpr double kMotionJump = 0.6;

cv::Size fitLongSide(cv::Size s, int side) {
    const int longSide = std::max(s.width, s.height);
    if (longSide <= side) return s;
    const double k = static_cast<double>(side) / longSide;
    return {std::max(1, cvRound(s.width * k)), std::max(1, cvRound(s.height * k))};
}

cv::Rect toPixels(const cv::Rect2f& r, cv::Size s) {
    cv::Rect px(cvRound(r.x * s.width), cvRound(r.y * s.height),
                cvRound(r.width * s.width), cvRound(r.height * s.height));
    return px & cv::Rect(0, 0, s.width, s.height);
}

cv::Mat resizedRgb(const cv::Mat& rgba, cv::Size size) {
    cv::Mat small, rgb;
    if (size == rgba.size()) {
        small = rgba;
    } else {
        cv::resize(rgba, small, size, 0, 0, cv::INTER_AREA);
    }
    cv::cvtColor(small, rgb, cv::COLOR_RGBA2RGB);
    return rgb;
}

// ---------------------------------------------------------------------------
// Segmentation
// ---------------------------------------------------------------------------

// Person-shaped priors in head-box units (FaceLocator's box: eyes at 0.41 of its height,
// top near the hairline, bottom near the chin): a head ellipse plus a body outline (right
// half from the neck down, mirrored) closed along the frame bottom.
struct Silhouette {
    double headY, headRx, headRy;   // ellipse center below the box top, radii
    std::vector<cv::Point2d> side;  // right-hand body outline (dx, dy), top to bottom
    double baseHalf;                // half width at the frame bottom
};

// Core: deliberately tight, the probable subject; GrabCut grows it into matching colors
// (hair, wide shoulders). GrabCut mostly keeps regions in the class they start in, so
// background inside a generous core seeds the subject color model and stays sharp.
const Silhouette kCore{0.40, 0.50, 0.62, {{0.28, 0.85}, {0.28, 1.30}, {0.95, 1.75}}, 1.15};
// Reach: the furthest a head-and-shoulders subject plausibly extends: hair up to 0.4 box
// above the hairline, ears, and shoulders no higher than a line sloping down from the jaw.
// Outside every reach is definite background, which keeps chair backs and shelves poking
// up behind the shoulders out of the subject.
const Silhouette kReach{0.38, 0.80, 0.78, {{0.55, 0.92}, {1.60, 1.22}, {2.50, 1.45}}, 2.80};
// Head core plus a margin for temple hair and ears (refineHeads; only the head is used).
const Silhouette kHeadTrust{0.40, 0.62, 0.68, {}, 0.0};
// Typical shoulders (resolveBody): where clothes and background share colors, the outline
// leans toward this shape instead of GrabCut's shortest cut (a straight vertical edge).
const Silhouette kShoulders{0.40, 0.50, 0.62, {{0.30, 0.88}, {0.75, 1.08}, {1.30, 1.28}, {1.60, 1.55}}, 1.80};

constexpr int kGmmComponents = 5;     // OpenCV GrabCut's model layout
constexpr double kEvidenceClip = 8.0; // |log likelihood ratio| cap per pixel
constexpr double kDecisive = 3.0;     // local mean evidence above which color decides alone
constexpr double kPriorGain = 2.5;    // shoulder prior log-odds at full strength
constexpr double kPriorReach = 0.4;   // ... reached this many face widths from its outline
constexpr double kMirrorGain = 2.0;   // log-odds borrowed from a decided mirror-image pixel

void drawHead(cv::Mat& dst, const cv::Rect& f, const Silhouette& s) {
    cv::ellipse(dst, cv::Point(cvRound(f.x + f.width / 2.0), cvRound(f.y + s.headY * f.height)),
                cv::Size(cvRound(s.headRx * f.width), cvRound(s.headRy * f.height)), 0, 0, 360,
                cv::Scalar(255), cv::FILLED);
}

void drawSilhouette(cv::Mat& dst, const cv::Rect& f, const Silhouette& s) {
    drawHead(dst, f, s);
    const double cx = f.x + f.width / 2.0;
    auto pt = [&](double dx, double dy) {
        return cv::Point(cvRound(cx + dx * f.width), std::min(dst.rows, cvRound(f.y + dy * f.height)));
    };
    std::vector<cv::Point> body;
    for (const auto& p : s.side) body.push_back(pt(p.x, p.y));
    body.emplace_back(cvRound(cx + s.baseHalf * f.width), dst.rows);
    body.emplace_back(cvRound(cx - s.baseHalf * f.width), dst.rows);
    for (auto it = s.side.rbegin(); it != s.side.rend(); ++it) body.push_back(pt(-it->x, it->y));
    cv::fillPoly(dst, std::vector<std::vector<cv::Point>>{body}, cv::Scalar(255));
}

// Eyes, nose and mouth: always subject.
cv::Rect innerFace(const cv::Rect& f) {
    return {f.x + f.width / 5, f.y + f.height / 6, f.width * 3 / 5, f.height * 2 / 3};
}

// Re-segments each head with color models of its own: skin + hair against the background
// right around the head. The global model also learns the clothes as subject, so a dark
// chair or shelf beside dark hair matches a black shirt there and would stay sharp.
void refineHeads(const cv::Mat& rgb, const std::vector<cv::Rect>& faces, const cv::Mat& core,
                 const cv::Mat& reach, cv::Mat& fg) {
    const cv::Rect frame(0, 0, rgb.cols, rgb.rows);
    for (const auto& f : faces) {
        const int chin = cvRound(f.y + 0.98 * f.height);
        const cv::Rect crop = cv::Rect(cvRound(f.x - 0.45 * f.width), cvRound(f.y - 0.55 * f.height),
                                       cvRound(1.9 * f.width), cvRound(1.75 * f.height)) & frame;
        if (crop.width < 12 || crop.height < 12 || chin <= crop.y) continue;

        cv::Mat gc(crop.size(), CV_8UC1, cv::Scalar(cv::GC_BGD));
        gc.setTo(cv::Scalar(cv::GC_PR_BGD), reach(crop));
        gc.setTo(cv::Scalar(cv::GC_PR_FGD), core(crop));
        const cv::Rect inner = ((innerFace(f) & frame) - crop.tl()) & cv::Rect(cv::Point(), crop.size());
        if (inner.area() > 0) gc(inner).setTo(cv::Scalar(cv::GC_FGD));
        const int bgCount = cv::countNonZero((gc == cv::GC_BGD) | (gc == cv::GC_PR_BGD));
        if (bgCount < 64 || static_cast<int>(gc.total()) - bgCount < 64) continue;

        cv::Mat bgdModel, fgdModel;
        cv::grabCut(rgb(crop), gc, cv::Rect(), bgdModel, fgdModel, 5, cv::GC_INIT_WITH_MASK);

        // Above the chin, the head result replaces the global one in the ring out to the
        // head reach, and only adds to it close to the head (kHeadTrust: short dark temple
        // hair can match a dark background right beside it, and the global pass keeps it).
        // The neck and body keep the global result.
        cv::Mat ring(rgb.size(), CV_8UC1, cv::Scalar(0));
        cv::Mat inside(rgb.size(), CV_8UC1, cv::Scalar(0));
        drawHead(ring, f, kReach);
        drawHead(inside, f, kHeadTrust);
        if (chin < ring.rows) ring.rowRange(std::max(0, chin), ring.rows).setTo(0);
        ring.setTo(0, inside);
        const cv::Mat local = (gc == cv::GC_FGD) | (gc == cv::GC_PR_FGD);
        cv::Mat dst = fg(crop);
        local.copyTo(dst, ring(crop));
        cv::bitwise_or(dst, local, dst, inside(crop));
    }
}

// GrabCut's Gaussian mixture color model, read back from the model array it returns
// (weights, then RGB means, then 3x3 covariances).
class ColorModel {
public:
    explicit ColorModel(const cv::Mat& model) {
        if (model.type() != CV_64FC1 || static_cast<int>(model.total()) != 13 * kGmmComponents) return;
        const double* c = model.ptr<double>(0);
        for (int k = 0; k < kGmmComponents; ++k) {
            if (c[k] <= 0) continue;
            const cv::Matx33d cov(c + 4 * kGmmComponents + 9 * k);
            const double det = cv::determinant(cov);
            if (det <= 1e-9) continue;
            comps_.push_back({cv::Vec3d(c + kGmmComponents + 3 * k), cov.inv(),
                              std::log(c[k]) - 0.5 * std::log(det)});
        }
    }
    bool empty() const { return comps_.empty(); }
    double logLikelihood(const cv::Vec3b& px) const {
        double best = -1e30;
        double terms[kGmmComponents];
        int n = 0;
        for (const auto& g : comps_) {
            const cv::Vec3d d = cv::Vec3d(px[0], px[1], px[2]) - g.mean;
            const double v = g.logNorm - 0.5 * d.dot(g.inv * d);
            terms[n++] = v;
            best = std::max(best, v);
        }
        double sum = 0;
        for (int i = 0; i < n; ++i) sum += std::exp(terms[i] - best);
        return best + std::log(sum);
    }

private:
    struct Component {
        cv::Vec3d mean;
        cv::Matx33d inv;
        double logNorm;
    };
    std::vector<Component> comps_;
};

// Below each head, GrabCut's color models can't tell a black shirt from a dark wall; the
// smoothness term then cuts the shoulders off along the shortest (vertical) line. Where
// the local color evidence is weak, a typical shoulder shape plus the mirror image of the
// other shoulder (when that one is clearly subject, against a lighter wall say) add the
// missing shoulder back. Only adds: wide shoulders GrabCut kept stay, and a mistake here
// keeps background that looks like the clothes next to it.
void resolveBody(const cv::Mat& rgb, const std::vector<cv::Rect>& faces, const cv::Mat& definite,
                 const cv::Mat& bgdModel, const cv::Mat& fgdModel, cv::Mat& fg) {
    const ColorModel fgColor(fgdModel), bgColor(bgdModel);
    if (fgColor.empty() || bgColor.empty()) return;
    const cv::Mat decided = fg.clone();
    for (const auto& f : faces) {
        const int top = std::clamp(cvRound(f.y + 0.98 * f.height), 0, rgb.rows);
        cv::Mat zone(rgb.size(), CV_8UC1, cv::Scalar(0));
        drawSilhouette(zone, f, kReach);
        zone.rowRange(0, top).setTo(0);
        zone.setTo(0, definite);
        const cv::Rect area = cv::boundingRect(zone);
        if (area.area() == 0) continue;

        // Local color evidence: clipped log likelihood ratio, averaged over a patch.
        cv::Mat ratio(rgb.size(), CV_32F, cv::Scalar(0));
        for (int y = area.y; y < area.br().y; ++y) {
            const auto* px = rgb.ptr<cv::Vec3b>(y);
            auto* out = ratio.ptr<float>(y);
            for (int x = area.x; x < area.br().x; ++x) {
                const double v = fgColor.logLikelihood(px[x]) - bgColor.logLikelihood(px[x]);
                out[x] = static_cast<float>(std::clamp(v, -kEvidenceClip, kEvidenceClip));
            }
        }
        // A fine scale too, so pixels right beside a clear edge (where the coarse patch
        // straddles both sides and averages out) still count as decided.
        const int r = std::max(1, cvRound(f.width / 10.0));
        const int rFine = std::max(1, r / 3);
        cv::Mat evidence, fine;
        cv::boxFilter(ratio, evidence, -1, cv::Size(2 * r + 1, 2 * r + 1));
        cv::boxFilter(ratio, fine, -1, cv::Size(2 * rFine + 1, 2 * rFine + 1));

        // Shoulder prior: signed distance to the typical outline, in face widths.
        cv::Mat shape(rgb.size(), CV_8UC1, cv::Scalar(0));
        drawSilhouette(shape, f, kShoulders);
        cv::Mat dIn, dOut;
        cv::distanceTransform(shape, dIn, cv::DIST_L2, 3);
        cv::distanceTransform(~shape, dOut, cv::DIST_L2, 3);
        const double unit = 1.0 / (kPriorReach * f.width);

        // Log-odds per pixel: GrabCut's decision where color is decisive (or outside the
        // zone), else evidence + shoulder prior + mirror. Smoothed before thresholding so
        // the added outline is a clean curve rather than following patch-to-patch noise.
        const float sure = static_cast<float>(kDecisive + kPriorGain + kMirrorGain);
        cv::Mat score(rgb.size(), CV_32F, cv::Scalar(-sure));
        score.setTo(cv::Scalar(sure), decided);
        cv::Mat open(rgb.size(), CV_8UC1, cv::Scalar(0));  // zone pixels color can't decide
        const double cx2 = 2.0 * (f.x + f.width / 2.0);
        for (int y = area.y; y < area.br().y; ++y) {
            const auto* z = zone.ptr<uint8_t>(y);
            const auto* e = evidence.ptr<float>(y);
            const auto* ef = fine.ptr<float>(y);
            const auto* in = dIn.ptr<float>(y);
            const auto* out = dOut.ptr<float>(y);
            const auto* d = decided.ptr<uint8_t>(y);
            auto* s = score.ptr<float>(y);
            auto* o = open.ptr<uint8_t>(y);
            for (int x = area.x; x < area.br().x; ++x) {
                if (!z[x] || std::fabs(e[x]) >= kDecisive || std::fabs(ef[x]) >= kDecisive) continue;
                double v = e[x] + kPriorGain * std::clamp((in[x] - out[x]) * unit, -1.0, 1.0);
                const int xm = cvRound(cx2 - x);
                if (xm >= 0 && xm < rgb.cols && d[xm] && e[xm] > 0) {
                    v += kMirrorGain * std::min(e[xm] / kDecisive, 1.0);
                }
                s[x] = static_cast<float>(v);
                o[x] = 255;
            }
        }
        cv::GaussianBlur(score, score, cv::Size(0, 0), std::max(1.0, f.width / 12.0));
        fg.setTo(cv::Scalar(255), open & (score > 0));
    }
}

// GrabCut seeded with person-shaped priors per face (plus a per-head pass), or a centered
// rectangle when no face was found. Returns a binary (0/255) subject mask.
cv::Mat segmentSubject(const cv::Mat& rgb, const std::vector<cv::Rect>& faces) {
    const int w = rgb.cols;
    const int h = rgb.rows;
    const cv::Rect frame(0, 0, w, h);
    cv::Mat gc(h, w, CV_8UC1, cv::Scalar(cv::GC_PR_BGD));
    cv::Mat bgdModel, fgdModel;

    if (faces.empty()) {
        const cv::Rect rect(w / 6, h / 10, w * 2 / 3, h * 9 / 10 - 1);
        cv::grabCut(rgb, gc, rect, bgdModel, fgdModel, 5, cv::GC_INIT_WITH_RECT);
    } else {
        // Person-shaped priors per face: a tight core as probable subject, a wide reach as
        // probable background, definite background outside every reach (see kCore/kReach).
        cv::Mat core(h, w, CV_8UC1, cv::Scalar(0));
        cv::Mat reach(h, w, CV_8UC1, cv::Scalar(0));
        for (const auto& f : faces) {
            drawSilhouette(core, f, kCore);
            drawSilhouette(reach, f, kReach);
        }
        gc.setTo(cv::Scalar(cv::GC_BGD));
        gc.setTo(cv::Scalar(cv::GC_PR_BGD), reach);
        gc.setTo(cv::Scalar(cv::GC_PR_FGD), core);

        // Definite foreground: inner face and a neck/chest strip.
        for (const auto& f : faces) {
            const cv::Rect inner = innerFace(f) & frame;
            const cv::Rect chest = cv::Rect(f.x + f.width / 4, f.y + f.height, f.width / 2,
                                            static_cast<int>(0.8 * f.height)) & frame;
            if (inner.area() > 0) gc(inner).setTo(cv::Scalar(cv::GC_FGD));
            if (chest.area() > 0) gc(chest).setTo(cv::Scalar(cv::GC_FGD));
        }

        // GrabCut needs background samples; a face filling the frame leaves none.
        if (cv::countNonZero((gc == cv::GC_BGD) | (gc == cv::GC_PR_BGD)) == 0) {
            gc(cv::Rect(0, 0, w, std::max(2, h / 40))).setTo(cv::Scalar(cv::GC_PR_BGD));
        }
        cv::grabCut(rgb, gc, cv::Rect(), bgdModel, fgdModel, 5, cv::GC_INIT_WITH_MASK);
        cv::Mat fg = (gc == cv::GC_FGD) | (gc == cv::GC_PR_FGD);
        resolveBody(rgb, faces, gc == cv::GC_FGD, bgdModel, fgdModel, fg);
        refineHeads(rgb, faces, core, reach, fg);
        return fg;
    }
    return (gc == cv::GC_FGD) | (gc == cv::GC_PR_FGD);
}

// Keeps the components that overlap a seed rectangle (or, when none does, the largest one),
// and any component of at least keepRelArea times the largest one's area (0 = none).
void keepSubjectComponents(cv::Mat& mask, const std::vector<cv::Rect>& seeds, double keepRelArea) {
    cv::Mat labels, stats, centroids;
    const int n = cv::connectedComponentsWithStats(mask, labels, stats, centroids, 8, CV_32S);
    if (n <= 1) return;

    std::vector<uint8_t> keep(static_cast<size_t>(n), 0);
    bool any = false;
    for (int i = 1; i < n; ++i) {
        const cv::Rect r(stats.at<int>(i, cv::CC_STAT_LEFT), stats.at<int>(i, cv::CC_STAT_TOP),
                         stats.at<int>(i, cv::CC_STAT_WIDTH), stats.at<int>(i, cv::CC_STAT_HEIGHT));
        for (const auto& s : seeds) {
            if ((r & s).area() > 0) {
                keep[static_cast<size_t>(i)] = 1;
                any = true;
                break;
            }
        }
    }
    int best = 1;
    for (int i = 2; i < n; ++i) {
        if (stats.at<int>(i, cv::CC_STAT_AREA) > stats.at<int>(best, cv::CC_STAT_AREA)) best = i;
    }
    if (!any) keep[static_cast<size_t>(best)] = 1;
    if (keepRelArea > 0) {
        const double minArea = keepRelArea * stats.at<int>(best, cv::CC_STAT_AREA);
        for (int i = 1; i < n; ++i) {
            if (stats.at<int>(i, cv::CC_STAT_AREA) >= minArea) keep[static_cast<size_t>(i)] = 1;
        }
    }
    for (int r = 0; r < mask.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        uint8_t* m = mask.ptr<uint8_t>(r);
        for (int c = 0; c < mask.cols; ++c) m[c] = keep[static_cast<size_t>(l[c])] ? 255 : 0;
    }
}

// Fills enclosed background specks (e.g. GrabCut holes in clothing) smaller than maxArea.
// atBottom: holes open to the bottom edge of the frame count as enclosed too.
void fillSmallHoles(cv::Mat& mask, double maxArea, bool atBottom) {
    cv::Mat holes = mask == 0;
    cv::Mat labels, stats, centroids;
    const int n = cv::connectedComponentsWithStats(holes, labels, stats, centroids, 4, CV_32S);
    std::vector<uint8_t> fill(static_cast<size_t>(n), 0);
    for (int i = 1; i < n; ++i) {
        const int x = stats.at<int>(i, cv::CC_STAT_LEFT);
        const int y = stats.at<int>(i, cv::CC_STAT_TOP);
        const int cw = stats.at<int>(i, cv::CC_STAT_WIDTH);
        const int ch = stats.at<int>(i, cv::CC_STAT_HEIGHT);
        const bool touchesBorder = x == 0 || y == 0 || x + cw == mask.cols || (!atBottom && y + ch == mask.rows);
        if (!touchesBorder && stats.at<int>(i, cv::CC_STAT_AREA) < maxArea) fill[static_cast<size_t>(i)] = 1;
    }
    for (int r = 0; r < mask.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        uint8_t* m = mask.ptr<uint8_t>(r);
        for (int c = 0; c < mask.cols; ++c) {
            if (fill[static_cast<size_t>(l[c])]) m[c] = 255;
        }
    }
}

void cleanMask(cv::Mat& fg, const std::vector<cv::Rect>& seeds, double holeFrac, bool holesAtBottom,
               double keepRelArea) {
    const int w = fg.cols;
    const int open = std::max(3, (w / 128) | 1);
    const int close = std::max(5, (w / 72) | 1);
    cv::morphologyEx(fg, fg, cv::MORPH_OPEN, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(open, open)));
    cv::morphologyEx(fg, fg, cv::MORPH_CLOSE, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(close, close)));
    keepSubjectComponents(fg, seeds, keepRelArea);
    fillSmallHoles(fg, holeFrac * fg.total(), holesAtBottom);
    // Smooth GrabCut's pixel staircase and nicks (or the network's coarse outline) so the
    // outline, and the blur edge that follows it, is even along the head and shoulders.
    cv::GaussianBlur(fg, fg, cv::Size(0, 0), std::max(1.0, w / 400.0));
    cv::threshold(fg, fg, 127, 255, cv::THRESH_BINARY);
}

// Subject mask (0/255, segmentation resolution) from the segmentation network's person
// probability, or empty when it found no convincing person and GrabCut should decide: with
// faces, the main one must be marked (a face on a poster, or a person it missed); without,
// the person must fill some of the frame. Blobs away from every face are kept only when
// large (another person whose face was not detected), which drops stray false positives.
cv::Mat networkMask(const cv::Mat& prob, cv::Size segSize, const std::vector<cv::Rect>& faces) {
    cv::Mat p;
    cv::resize(prob, p, segSize, 0, 0, cv::INTER_CUBIC);
    cv::Mat fg = p > 0.5;
    cleanMask(fg, faces, kNetHoleFrac, true, kNetKeepArea);
    if (faces.empty()) {
        if (cv::countNonZero(fg) < kNetMinArea * fg.total()) return {};
    } else {
        const cv::Rect inner = innerFace(faces[0]) & cv::Rect(0, 0, segSize.width, segSize.height);
        if (inner.area() == 0 || cv::countNonZero(fg(inner)) < kNetFaceCover * inner.area()) return {};
    }
    return fg;
}

// ---------------------------------------------------------------------------
// Matte refinement: fast color guided filter (He et al.). Coefficients are solved
// at the segmentation resolution and applied with the higher-resolution guide, so
// the matte follows real image edges (hair, shoulders) instead of GrabCut's blocks.
// ---------------------------------------------------------------------------

cv::Mat refineMatte(const cv::Mat& rgbLow, const cv::Mat& maskLow, const cv::Mat& rgbHigh) {
    const int r = std::max(2, rgbLow.cols / 160);
    const cv::Size k(2 * r + 1, 2 * r + 1);
    auto box = [&k](const cv::Mat& m) {
        cv::Mat o;
        cv::boxFilter(m, o, CV_32F, k);
        return o;
    };

    cv::Mat iLow;
    rgbLow.convertTo(iLow, CV_32FC3, 1.0 / 255.0);
    std::vector<cv::Mat> I;
    cv::split(iLow, I);
    cv::Mat p;
    maskLow.convertTo(p, CV_32F, 1.0 / 255.0);

    const cv::Mat mR = box(I[0]), mG = box(I[1]), mB = box(I[2]), mP = box(p);
    const cv::Mat cR = box(I[0].mul(p)) - mR.mul(mP);
    const cv::Mat cG = box(I[1].mul(p)) - mG.mul(mP);
    const cv::Mat cB = box(I[2].mul(p)) - mB.mul(mP);

    const cv::Mat vRR = box(I[0].mul(I[0])) - mR.mul(mR) + kMatteEps;
    const cv::Mat vRG = box(I[0].mul(I[1])) - mR.mul(mG);
    const cv::Mat vRB = box(I[0].mul(I[2])) - mR.mul(mB);
    const cv::Mat vGG = box(I[1].mul(I[1])) - mG.mul(mG) + kMatteEps;
    const cv::Mat vGB = box(I[1].mul(I[2])) - mG.mul(mB);
    const cv::Mat vBB = box(I[2].mul(I[2])) - mB.mul(mB) + kMatteEps;

    // Inverse of the symmetric 3x3 covariance (adjugate / determinant), per pixel.
    const cv::Mat iRR = vGG.mul(vBB) - vGB.mul(vGB);
    const cv::Mat iRG = vGB.mul(vRB) - vRG.mul(vBB);
    const cv::Mat iRB = vRG.mul(vGB) - vGG.mul(vRB);
    const cv::Mat iGG = vRR.mul(vBB) - vRB.mul(vRB);
    const cv::Mat iGB = vRB.mul(vRG) - vRR.mul(vGB);
    const cv::Mat iBB = vRR.mul(vGG) - vRG.mul(vRG);
    const cv::Mat det = iRR.mul(vRR) + iRG.mul(vRG) + iRB.mul(vRB);

    cv::Mat aR = (iRR.mul(cR) + iRG.mul(cG) + iRB.mul(cB)) / det;
    cv::Mat aG = (iRG.mul(cR) + iGG.mul(cG) + iGB.mul(cB)) / det;
    cv::Mat aB = (iRB.mul(cR) + iGB.mul(cG) + iBB.mul(cB)) / det;
    cv::Mat b = mP - aR.mul(mR) - aG.mul(mG) - aB.mul(mB);

    // How much of the mask's local variance the color model explains (R^2; p is binary so
    // var(p) = mP - mP^2). Low where subject and background share colors (dark hair on a
    // dark shelf): there the filter's output is a guess, so the mask is used instead.
    cv::Mat fit = (aR.mul(cR) + aG.mul(cG) + aB.mul(cB) + kFitFloor) / (mP - mP.mul(mP) + kFitFloor);
    fit = box(fit);

    aR = box(aR);
    aG = box(aG);
    aB = box(aB);
    b = box(b);

    const cv::Size hi = rgbHigh.size();
    cv::Mat iHigh;
    rgbHigh.convertTo(iHigh, CV_32FC3, 1.0 / 255.0);
    std::vector<cv::Mat> H;
    cv::split(iHigh, H);
    cv::resize(aR, aR, hi, 0, 0, cv::INTER_LINEAR);
    cv::resize(aG, aG, hi, 0, 0, cv::INTER_LINEAR);
    cv::resize(aB, aB, hi, 0, 0, cv::INTER_LINEAR);
    cv::resize(b, b, hi, 0, 0, cv::INTER_LINEAR);
    cv::Mat q = aR.mul(H[0]) + aG.mul(H[1]) + aB.mul(H[2]) + b;

    // The guided filter copies local texture into the matte for up to ~2 filter radii
    // either side of the outline, which leaves patches of half-sharp background (and
    // half-blurred clothing) of uneven width. Trust it only in a narrow band around the
    // outline, tapering to the clean binary mask, and push its mid-grays to a decision.
    cv::Mat up, bin;
    cv::resize(maskLow, up, hi, 0, 0, cv::INTER_LINEAR);
    cv::threshold(up, bin, 127, 255, cv::THRESH_BINARY);
    cv::Mat dIn, dOut;
    cv::distanceTransform(bin, dIn, cv::DIST_L2, 3);       // subject pixels: distance to background
    cv::distanceTransform(~bin, dOut, cv::DIST_L2, 3);     // background pixels: distance to subject
    const double band = std::max(4.0, std::max(hi.width, hi.height) * kMatteBandFrac);
    cv::Mat t = cv::max(1.0 - (dIn + dOut) * (1.0 / band), 0.0);
    cv::Mat weight = t.mul(t).mul(3.0 - 2.0 * t);  // smoothstep taper
    cv::resize(fit, fit, hi, 0, 0, cv::INTER_LINEAR);
    t = cv::min(cv::max((fit - kFitLow) * (1.0 / (kFitHigh - kFitLow)), 0.0), 1.0);
    weight = weight.mul(t.mul(t).mul(3.0 - 2.0 * t));

    t = cv::min(cv::max((q - kMatteLow) * (1.0 / (kMatteHigh - kMatteLow)), 0.0), 1.0);
    const cv::Mat decided = t.mul(t).mul(3.0 - 2.0 * t);

    cv::Mat soft;  // binary mask with a ~1 px anti-aliased edge
    bin.convertTo(soft, CV_32F, 1.0 / 255.0);
    cv::GaussianBlur(soft, soft, cv::Size(0, 0), 0.8);

    const cv::Mat alpha = soft + weight.mul(decided - soft);
    cv::Mat alpha8;
    alpha.convertTo(alpha8, CV_8U, 255.0);  // saturates to [0, 255]
    return alpha8;
}

// ---------------------------------------------------------------------------
// Lens blur
// ---------------------------------------------------------------------------

// Anti-aliased flat disc: the shape a real aperture gives out-of-focus points.
cv::Mat discKernel(float radius) {
    const int r = std::max(1, static_cast<int>(std::ceil(radius)));
    cv::Mat k(2 * r + 1, 2 * r + 1, CV_32F);
    for (int y = -r; y <= r; ++y) {
        auto* row = k.ptr<float>(y + r);
        for (int x = -r; x <= r; ++x) {
            const float d = std::sqrt(static_cast<float>(x * x + y * y));
            row[x + r] = std::clamp(radius + 0.5f - d, 0.f, 1.f);
        }
    }
    k /= cv::sum(k)[0];
    return k;
}

// Normalized-convolution disc blur of the background in linear light, in two steps so
// several radii can share the preparation. Highlights get extra energy so they bloom into
// bright discs; subject pixels carry no weight, so their colors never bleed into the bokeh.

// What gets blurred (CV_32FC4): energy-weighted linear RGB and the background weight.
cv::Mat lensStack(const cv::Mat& rgba, cv::Size size, const cv::Mat& alpha8) {
    const cv::Mat rgb = resizedRgb(rgba, size);
    cv::Mat toLinear(1, 256, CV_32F);
    for (int i = 0; i < 256; ++i) toLinear.at<float>(i) = std::pow(i / 255.f, kGamma);
    cv::Mat lin;
    cv::LUT(rgb, toLinear, lin);
    std::vector<cv::Mat> c;
    cv::split(lin, c);

    cv::Mat luma = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
    cv::Mat over;
    cv::max(luma - kHighlightThreshold, 0.0, over);
    over *= 1.0 / (1.0 - kHighlightThreshold);
    const cv::Mat boost = 1.0 + kHighlightGain * over.mul(over);

    cv::Mat alpha;
    cv::resize(alpha8, alpha, size, 0, 0, cv::INTER_LINEAR);
    alpha.convertTo(alpha, CV_32F, 1.0 / 255.0);
    cv::Mat bgW = 1.0 - alpha;
    bgW = bgW.mul(bgW);  // partially-subject edge pixels contribute little
    const cv::Mat energy = boost.mul(bgW);

    cv::Mat planes[] = {c[0].mul(energy), c[1].mul(energy), c[2].mul(energy), bgW};
    cv::Mat stack;
    cv::merge(planes, 4, stack);
    return stack;
}

// The background as an aperture of that disc radius renders it (CV_8UC3, sRGB).
cv::Mat lensBlur(const cv::Mat& stack, float radius) {
    cv::Mat blurred;
    cv::filter2D(stack, blurred, -1, discKernel(radius), cv::Point(-1, -1), 0, cv::BORDER_REFLECT);

    std::vector<cv::Mat> b;
    cv::split(blurred, b);
    const cv::Mat den = cv::max(b[3], 1e-6);
    cv::Mat out3;
    cv::Mat outPlanes[] = {b[0] / den, b[1] / den, b[2] / den};
    cv::merge(outPlanes, 3, out3);
    out3 = cv::min(cv::max(out3, 0.0), 1.0);
    cv::pow(out3, 1.0 / kGamma, out3);
    cv::Mat out8;
    out3.convertTo(out8, CV_8UC3, 255.0);
    return out8;
}

// ---------------------------------------------------------------------------
// Depth grading
// ---------------------------------------------------------------------------

float percentileOf(std::vector<float>& v, double p) {
    const size_t k = std::min(v.size() - 1, static_cast<size_t>(p * static_cast<double>(v.size() - 1)));
    std::nth_element(v.begin(), v.begin() + static_cast<long>(k), v.end());
    return v[k];
}

// This photo's depth scale: the subject's disparity, the disparity difference that counts as
// "far" (full blur), and the share of it within which the subject's matte already covers the
// blur (the depth of field of a subject found by distance; 0 for a segmented one).
struct DepthScale {
    float subject = 0.f;
    float range = 0.f;
    float inFocus = 0.f;
};

// How far each pixel is from the subject's distance, 0 (same distance) .. 1 (the far end of
// the background or beyond; things much nearer than the subject also reach 1), CV_32F at
// `size`. Disparity is only relative, so the scale is this photo's own: the subject's median
// against the background's far percentile. Empty when that range is too small to grade by
// (no usable depth: the caller blurs uniformly).
//
// The network's depth edge is soft and a little off the real outline, so background right
// beside the subject reads as near and would stay sharp as a halo around it. Within a band
// beside the subject the depth is therefore extrapolated from the background beyond the band;
// what really is at the subject's distance there (a chair back, the floor at the feet) keeps
// its depth, because the background just beyond is near as well.
//
// wholeSubject: also replace the depth everywhere under the subject by that of the background
// around it, in ever wider neighborhoods, so the map describes the scene behind the people
// only. The live preview needs that: it keeps one map while the people move, and their own
// (near) depth left in it would stay behind as a patch of weaker blur.
//
// scale: the subject was found by distance (subjectByDepth) and this is its scale; the
// farness then starts at the edge of its depth of field instead of at its distance.
cv::Mat backgroundFarness(const cv::Mat& disparity, const cv::Mat& alpha8, cv::Size size, bool wholeSubject = false,
                          const DepthScale* scale = nullptr) {
    cv::Mat d, a;
    cv::resize(disparity, d, size, 0, 0, cv::INTER_LINEAR);
    cv::resize(alpha8, a, size, 0, 0, cv::INTER_LINEAR);
    const cv::Mat background = a < 25;

    float dSubject, range, inFocus = 0.f;
    if (scale) {
        dSubject = scale->subject;
        range = scale->range;
        inFocus = scale->inFocus;
        if (range <= 0) return {};
    } else {
        std::vector<float> subj, back;
        for (int r = 0; r < size.height; r += 3) {
            const float* dr = d.ptr<float>(r);
            const uint8_t* ar = a.ptr<uint8_t>(r);
            for (int x = 0; x < size.width; x += 3) {
                if (ar[x] > 230) subj.push_back(dr[x]);
                else if (ar[x] < 25) back.push_back(dr[x]);
            }
        }
        if (subj.size() < 50 || back.size() < 50) return {};
        double lo, hi;
        cv::minMaxLoc(d, &lo, &hi);
        dSubject = percentileOf(subj, 0.5);
        range = dSubject - percentileOf(back, kDepthFarPercentile);
        if (range <= 0 || range < kDepthMinSpread * (hi - lo)) return {};
    }

    const int band = std::max(3, cvRound(std::max(size.width, size.height) * kDepthBandFrac));
    cv::Mat beyond;
    cv::erode(background, beyond, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(2 * band + 1, 2 * band + 1)));
    cv::Mat w, num, den;
    beyond.convertTo(w, CV_32F, 1.0 / 255.0);
    const cv::Mat known = d.mul(w);
    cv::GaussianBlur(known, num, cv::Size(0, 0), band);
    cv::GaussianBlur(w, den, cv::Size(0, 0), band);
    const cv::Mat fill = num / cv::max(den, 1e-4);
    fill.copyTo(d, (beyond == 0) & (den > 0.02));
    if (wholeSubject) {
        cv::Mat todo = (beyond == 0) & (den <= 0.02);
        const double limit = 2.0 * std::max(size.width, size.height);
        for (double s = band * 2.5; s < limit && cv::countNonZero(todo) > 0; s *= 2.5) {
            cv::GaussianBlur(known, num, cv::Size(0, 0), s);
            cv::GaussianBlur(w, den, cv::Size(0, 0), s);
            const cv::Mat wider = num / cv::max(den, 1e-4);
            const cv::Mat reached = todo & (den > 0.02);
            wider.copyTo(d, reached);
            todo.setTo(0, reached);
        }
    }

    cv::Mat farness = cv::abs(dSubject - d) * (1.0 / range);
    if (inFocus > 0) farness = cv::max(farness - inFocus, 0.0) * (1.0 / (1.0 - inFocus));
    farness = cv::min(farness, 1.0);
    cv::GaussianBlur(farness, farness, cv::Size(0, 0), std::max(1.0, std::max(size.width, size.height) * 0.01));
    return farness;
}

// Keeps the connected parts of a 0/255 mask that share pixels with `seeds` (at least 1% of the
// part), or the largest part when none does.
void keepJoined(cv::Mat& mask, const cv::Mat& seeds) {
    cv::Mat labels, stats, centroids;
    const int n = cv::connectedComponentsWithStats(mask, labels, stats, centroids, 8, CV_32S);
    if (n <= 2) return;
    std::vector<int> shared(static_cast<size_t>(n), 0);
    for (int r = 0; r < labels.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        const uint8_t* s = seeds.ptr<uint8_t>(r);
        for (int c = 0; c < labels.cols; ++c) {
            if (s[c]) ++shared[static_cast<size_t>(l[c])];
        }
    }
    std::vector<uint8_t> keep(static_cast<size_t>(n), 0);
    bool any = false;
    int largest = 1;
    for (int i = 1; i < n; ++i) {
        const int area = stats.at<int>(i, cv::CC_STAT_AREA);
        if (area > stats.at<int>(largest, cv::CC_STAT_AREA)) largest = i;
        if (shared[static_cast<size_t>(i)] * 100 >= area) {
            keep[static_cast<size_t>(i)] = 1;
            any = true;
        }
    }
    if (!any) keep[static_cast<size_t>(largest)] = 1;
    for (int r = 0; r < labels.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        uint8_t* m = mask.ptr<uint8_t>(r);
        for (int c = 0; c < labels.cols; ++c) m[c] = keep[static_cast<size_t>(l[c])] ? 255 : 0;
    }
}

// How far each pixel of a (smoothed) disparity or offset map stands in front of what is behind
// it on its row: its value minus the nearer of the farthest values to its left and to its right.
// A thing with something far on both sides (a head against a wall) stands out; the ground, a
// wall, or a subject running off both sides of the frame does not.
cv::Mat rowStandOut(const cv::Mat& v) {
    CV_Assert(v.type() == CV_32F);
    const int w = v.cols, h = v.rows;
    cv::Mat out(v.size(), CV_32F);
    std::vector<float> left(static_cast<size_t>(w));
    for (int y = 0; y < h; ++y) {
        const float* s = v.ptr<float>(y);
        float* o = out.ptr<float>(y);
        float m = s[0];
        for (int x = 0; x < w; ++x) left[static_cast<size_t>(x)] = m = std::min(m, s[x]);
        m = s[w - 1];
        for (int x = w - 1; x >= 0; --x) {
            m = std::min(m, s[x]);
            o[x] = s[x] - std::max(m, left[static_cast<size_t>(x)]);
        }
    }
    return out;
}

// What is in focus when nobody's face is in the picture: everything near the distance of the
// thing in the middle of the frame, as a lens would render it.
struct DepthSubject {
    cv::Mat mask;     // 0/255 at the segmentation size: inside the depth of field (empty = no usable depth)
    cv::Mat falloff;  // CV_32F 0..1, same size: 1 in focus, fading to 0 at the mask's edge where the
                      // distance changes gradually (the ground at the feet), 1 up to the edge where it
                      // jumps (the outline against something far)
    cv::Mat jump;     // 0/255, same size: where the distance jumps instead of sloping
    cv::Mat offset;   // CV_32F, same size: distance from the focus / range, the least within a small
                      // neighborhood (so it is only large where everything around is far too)
    cv::Mat rel;      // CV_32F, same size: signed (disparity - focus) / range, negative = farther
    DepthScale scale;
    float level = -1.f;  // the focus within the frame's depth range: 0 (far end) .. 1 (near end)
    // After a vote: the best distance farther than kFocusStayTol from the winner (another
    // thing), as a level, and its score as a share of the winner's. Under 0 = none.
    float rival = -1.f;
    float rivalScore = 0.f;
};

// The square of kFocusTapFrac of the long side around a normalized point, in a frame of `size`.
cv::Rect tapWindow(const cv::Point2f& p, cv::Size size) {
    const int r = std::max(1, cvRound(std::max(size.width, size.height) * kFocusTapFrac));
    const int x = cvRound(std::clamp(p.x, 0.f, 1.f) * (size.width - 1));
    const int y = cvRound(std::clamp(p.y, 0.f, 1.f) * (size.height - 1));
    return cv::Rect(x - r, y - r, 2 * r + 1, 2 * r + 1) & cv::Rect(0, 0, size.width, size.height);
}

// guess: optional 0/255 mask (any size) of what the segmentation network takes for the
// subject; the focus is then its median distance instead of the middle of the frame's.
// point: optional held tap (normalized), used without a guess: the focus is the median
// distance around it, and only what is joined to it stays sharp.
// stay: optional level of an earlier focus in the same scene (the viewfinder's, see
// kFocusStayTol), used without a guess or a point: the vote leans towards it.
DepthSubject subjectByDepth(const cv::Mat& disparity, cv::Size segSize, const cv::Mat* guess = nullptr,
                            const cv::Point2f* point = nullptr, float stay = -1.f) {
    DepthSubject out;
    const int w = disparity.cols, h = disparity.rows;
    if (w < 8 || h < 8) return out;

    std::vector<float> all(disparity.begin<float>(), disparity.end<float>());
    const float far = percentileOf(all, kDepthFarPercentile);
    const float near = percentileOf(all, 1.0 - kDepthFarPercentile);
    if (near - far <= 0) return out;

    float focus;
    if (guess) {
        cv::Mat g;
        cv::resize(*guess, g, disparity.size(), 0, 0, cv::INTER_NEAREST);
        std::vector<float> inside;
        for (int y = 0; y < h; ++y) {
            const float* dr = disparity.ptr<float>(y);
            const uint8_t* gr = g.ptr<uint8_t>(y);
            for (int x = 0; x < w; ++x) {
                if (gr[x]) inside.push_back(dr[x]);
            }
        }
        if (inside.size() < 50) return out;
        focus = percentileOf(inside, 0.5);
    } else if (point) {
        cv::Mat patch = disparity(tapWindow(*point, disparity.size())).clone();
        std::vector<float> v(patch.begin<float>(), patch.end<float>());
        if (v.empty()) return out;
        focus = percentileOf(v, 0.5);
    } else {
        // The distance most of the middle of the frame is at: a thing facing the camera fills
        // one stretch of the depth histogram, the ground and walls running away from it spread
        // thin. Near stretches count for more: the subject stands in front of the rest.
        // A wall behind the subject fills one stretch too (a good depth network makes it
        // perfectly flat), so what stands out on its row counts fully and the rest only
        // kFocusFlatWeight as much (see kFocusStandOut).
        cv::Mat smooth;
        cv::GaussianBlur(disparity, smooth, cv::Size(0, 0), std::max(1.0, std::max(w, h) * 0.005));
        const cv::Mat lift = rowStandOut(smooth) * (1.0 / ((near - far) * kFocusStandOut));
        constexpr int kBins = 32;
        double hist[kBins] = {};
        const double scale = kBins / static_cast<double>(near - far);
        for (int y = 0; y < h; ++y) {
            const float* dr = disparity.ptr<float>(y);
            const float* lr = lift.ptr<float>(y);
            const double v = ((y + 0.5) / h - 0.5) / kFocusCenterSigma;
            for (int x = 0; x < w; ++x) {
                const double u = ((x + 0.5) / w - 0.5) / kFocusCenterSigma;
                const int bin = std::clamp(static_cast<int>((dr[x] - far) * scale), 0, kBins - 1);
                const double stands = std::clamp(static_cast<double>(lr[x]), 0.0, 1.0);
                hist[bin] += std::exp(-0.5 * (u * u + v * v)) * (kFocusFlatWeight + (1.0 - kFocusFlatWeight) * stands);
            }
        }
        int best = 0;
        double bestScore = -1;
        double scores[kBins];
        for (int b = 0; b < kBins; ++b) {
            const double smooth = hist[std::max(b - 1, 0)] + 2 * hist[b] + hist[std::min(b + 1, kBins - 1)];
            double score = smooth * (kFocusNearBias + (1.0 - kFocusNearBias) * (b + 0.5) / kBins);
            if (stay >= 0 && std::fabs((b + 0.5) / kBins - stay) <= kFocusStayTol) score *= kFocusStayGain;
            scores[b] = score;
            if (score > bestScore) {
                bestScore = score;
                best = b;
            }
        }
        focus = far + static_cast<float>((best + 0.5) / scale);
        // The runner-up that would be another subject, for the log (PreviewChoice).
        int rival = -1;
        for (int b = 0; b < kBins; ++b) {
            if (std::abs(b - best) > kFocusStayTol * kBins && (rival < 0 || scores[b] > scores[rival])) rival = b;
        }
        if (rival >= 0 && bestScore > 0) {
            out.rival = static_cast<float>((rival + 0.5) / kBins);
            out.rivalScore = static_cast<float>(scores[rival] / bestScore);
        }
    }
    // Normally the range runs from the subject to the far end; when the thing in focus is
    // itself far (something nearer stands at the side), a share of the whole range.
    const float range = std::max(focus - far, 0.25f * (near - far));
    out.scale = {focus, range, static_cast<float>(kFocusEdge)};
    out.level = std::clamp((focus - far) / (near - far), 0.f, 1.f);

    cv::Mat d;
    cv::resize(disparity, d, segSize, 0, 0, cv::INTER_CUBIC);
    out.rel = (d - focus) * (1.0 / range);
    cv::Mat offset = cv::abs(out.rel);
    cv::Mat mask = offset < kFocusEdge;
    cleanMask(mask, {}, kNetHoleFrac, false, kFocusKeepArea);
    // Only what is joined to the subject (the ground it stands on) stays sharp with it. Other
    // things the depth puts at its distance (a strip of ceiling, a lamp: often wrongly) get the
    // light blur of that distance instead of standing out as sharp islands.
    cv::Mat seeds;
    if (guess) {
        cv::resize(*guess, seeds, segSize, 0, 0, cv::INTER_NEAREST);
    } else if (point) {
        seeds = cv::Mat(segSize, CV_8UC1, cv::Scalar(0));
        seeds(tapWindow(*point, segSize)).setTo(255);
    } else {
        seeds = cv::Mat(segSize, CV_8UC1, cv::Scalar(0));
        seeds(cv::Rect(segSize.width * 2 / 5, segSize.height * 2 / 5, segSize.width / 5, segSize.height / 5)).setTo(255);
    }
    keepJoined(mask, seeds);
    if (cv::countNonZero(mask) == 0) return out;

    // Where the distance jumps (an outline against something behind it) rather than slopes
    // (along a snout, over the ground): the gradient in ranges per long side.
    cv::Mat gx, gy, slope;
    cv::Sobel(d, gx, CV_32F, 1, 0, 3, 1.0 / 8.0);
    cv::Sobel(d, gy, CV_32F, 0, 1, 3, 1.0 / 8.0);
    cv::magnitude(gx, gy, slope);
    out.jump = slope > kFocusJump * range / std::max(segSize.width, segSize.height);
    cv::dilate(out.jump, out.jump, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(3, 3)));

    // The network's depth edge is soft: just inside an outline against something far the
    // offset already climbs. Each pixel therefore takes the best-focused offset in a small
    // neighborhood, which keeps the fade for gradual changes of distance (moved outward a
    // little) and removes it at jumps.
    const int band = std::max(2, cvRound(std::max(segSize.width, segSize.height) * kFocusBandFrac));
    cv::erode(offset, offset, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(2 * band + 1, 2 * band + 1)));
    cv::Mat t = cv::min(cv::max((offset - kFocusCore) * (1.0 / (kFocusEdge - kFocusCore)), 0.0), 1.0);
    out.falloff = 1.0 - t.mul(t).mul(3.0 - 2.0 * t);
    out.offset = offset;
    out.mask = mask;
    return out;
}

// The network's guess and the depth of field as one subject. The network's part counts where
// it belongs to the same thing as what is in focus: reachable from there without crossing a
// jump in distance. That keeps the ears of a head whose snout is in focus (the distance
// slopes up to them) and drops the door the network joined to an ear (the distance jumps at
// the ear's outline). Bays and holes in the joint outline are tested the same way: the
// inside of an ear the network left out is filled, the wall seen between two ears is not.
// A piece of the network's part cut off by a jump (an ear standing behind the forehead, or
// that door) is judged as a whole: kept when near (mean offset up to kFocusNearPiece of the
// range), dropped when far (from kFocusFarPiece), and in between kept when its colors are
// the confirmed subject's (kFocusColorMatch, Bhattacharyya coefficient of coarse RGB
// histograms): the depth alone cannot tell such an ear from such a door.
// Everything in the depth of field is part of the subject anyway. Updates the depth subject's
// mask and falloff in place; the falloff is 1 over the network's part and eases down to the
// depth's own beside it, so a body the network cut through fades instead of ending at that cut.
void mergeGuess(DepthSubject& focus, const cv::Mat& network, const cv::Mat& rgb) {
    const int side = std::max(network.cols, network.rows);
    const int bay = std::max(5, cvRound(side * kFocusBayFrac) | 1);
    cv::Mat candidates;
    cv::morphologyEx(network | focus.mask, candidates, cv::MORPH_CLOSE,
                     cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(bay, bay)));
    // What is clearly far is never part of the subject, however it is connected (the jumps
    // found are not a closed line everywhere).
    candidates.setTo(0, focus.offset >= kFocusFarPiece);

    const cv::Mat reachable = candidates & ~focus.jump;
    const cv::Mat seeds = network & focus.mask;
    cv::Mat labels;
    const int n = cv::connectedComponents(reachable, labels, 8, CV_32S);
    std::vector<uint8_t> keep(static_cast<size_t>(n), 0);
    for (int r = 0; r < labels.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        const uint8_t* s = seeds.ptr<uint8_t>(r);
        for (int c = 0; c < labels.cols; ++c) {
            if (s[c]) keep[static_cast<size_t>(l[c])] = 1;
        }
    }
    keep[0] = 0;

    // The cut-off pieces: size and mean offset of the network's pixels in each, then the
    // colors of those neither clearly near nor clearly far against the confirmed subject's.
    constexpr int kLevels = 6, kColors = kLevels * kLevels * kLevels;
    const auto colorBin = [](const cv::Vec3b& px) {
        return (px[0] * kLevels / 256) * kLevels * kLevels + (px[1] * kLevels / 256) * kLevels + px[2] * kLevels / 256;
    };
    std::vector<double> count(static_cast<size_t>(n), 0.0), offsetSum(static_cast<size_t>(n), 0.0);
    std::vector<double> subjectColors(kColors, 0.0);
    double subjectCount = 0;
    for (int r = 0; r < labels.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        const uint8_t* net = network.ptr<uint8_t>(r);
        const float* off = focus.offset.ptr<float>(r);
        const auto* px = rgb.ptr<cv::Vec3b>(r);
        for (int c = 0; c < labels.cols; ++c) {
            if (!net[c] || l[c] == 0) continue;
            const auto i = static_cast<size_t>(l[c]);
            if (keep[i]) {
                subjectColors[static_cast<size_t>(colorBin(px[c]))] += 1;
                subjectCount += 1;
            } else {
                count[i] += 1;
                offsetSum[i] += off[c];
            }
        }
    }
    const double minPiece = kFocusMinPiece * labels.total();
    std::vector<int> slot(static_cast<size_t>(n), -1);
    int undecided = 0;
    for (int i = 1; i < n; ++i) {
        const auto k = static_cast<size_t>(i);
        if (keep[k] || count[k] < minPiece) continue;
        const double mean = offsetSum[k] / count[k];
        if (mean <= kFocusNearPiece) keep[k] = 2;
        else if (mean < kFocusFarPiece && subjectCount > 0) slot[k] = undecided++;
    }
    if (undecided > 0) {
        std::vector<double> colors(static_cast<size_t>(undecided) * kColors, 0.0);
        for (int r = 0; r < labels.rows; ++r) {
            const int* l = labels.ptr<int>(r);
            const uint8_t* net = network.ptr<uint8_t>(r);
            const auto* px = rgb.ptr<cv::Vec3b>(r);
            for (int c = 0; c < labels.cols; ++c) {
                const int s = slot[static_cast<size_t>(l[c])];
                if (s >= 0 && net[c]) colors[static_cast<size_t>(s) * kColors + static_cast<size_t>(colorBin(px[c]))] += 1;
            }
        }
        for (int i = 1; i < n; ++i) {
            const auto k = static_cast<size_t>(i);
            if (slot[k] < 0) continue;
            double match = 0;
            for (int b = 0; b < kColors; ++b) {
                match += std::sqrt(colors[static_cast<size_t>(slot[k]) * kColors + static_cast<size_t>(b)] / count[k] *
                                   subjectColors[static_cast<size_t>(b)] / subjectCount);
            }
            if (match >= kFocusColorMatch) keep[k] = 2;
        }
    }

    cv::Mat guess(labels.size(), CV_8UC1);
    for (int r = 0; r < labels.rows; ++r) {
        const int* l = labels.ptr<int>(r);
        const uint8_t* net = network.ptr<uint8_t>(r);
        uint8_t* g = guess.ptr<uint8_t>(r);
        for (int c = 0; c < labels.cols; ++c) {
            // A cut-off piece brings only what the network marked, no filled bays.
            const uint8_t k = keep[static_cast<size_t>(l[c])];
            g[c] = (k == 1 || (k == 2 && net[c])) ? 255 : 0;
        }
    }
    // The jump itself is a few pixels wide; its near side belongs to the subject, and the
    // seam it leaves between two kept pieces is closed.
    const int rim = std::max(3, (side / 80) | 1);
    const cv::Mat rimKernel = cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(rim, rim));
    cv::dilate(guess, guess, rimKernel);
    cv::morphologyEx(guess, guess, cv::MORPH_CLOSE,
                     cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(2 * rim + 1, 2 * rim + 1)));
    guess &= candidates;
    const int open = std::max(3, (side / 100) | 1);
    cv::morphologyEx(guess, guess, cv::MORPH_OPEN, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(open, open)));
    focus.mask |= guess;

    const double ease = std::max(2.0, side * kFocusEaseFrac);
    const int grow = 2 * cvRound(2.0 * ease) + 1;
    cv::Mat wide, soft;
    cv::dilate(guess, wide, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(grow, grow)));
    wide.convertTo(soft, CV_32F, 1.0 / 255.0);
    cv::GaussianBlur(soft, soft, cv::Size(0, 0), ease);
    focus.falloff = cv::max(focus.falloff, soft);
}

// Keeps the connected parts of a 0/255 mask that share any pixel with `seeds` (none when
// nothing does).
void keepTouching(cv::Mat& mask, const cv::Mat& seeds) {
    cv::Mat labels;
    const int n = cv::connectedComponents(mask, labels, 8, CV_32S);
    std::vector<uint8_t> keep(static_cast<size_t>(n), 0);
    for (int y = 0; y < labels.rows; ++y) {
        const int* l = labels.ptr<int>(y);
        const uint8_t* s = seeds.ptr<uint8_t>(y);
        for (int x = 0; x < labels.cols; ++x) {
            if (s[x] && l[x] > 0) keep[static_cast<size_t>(l[x])] = 1;
        }
    }
    for (int y = 0; y < labels.rows; ++y) {
        const int* l = labels.ptr<int>(y);
        uint8_t* m = mask.ptr<uint8_t>(y);
        for (int x = 0; x < labels.cols; ++x) m[x] = keep[static_cast<size_t>(l[x])] ? 255 : 0;
    }
}

// The depth subject completed by what stands out (see kStandOut). Updates its mask and falloff
// in place: the falloff is 1 over the standing-out part, so a tail the depth puts behind the
// body is not faded out by its distance. The in-focus part that does not stand out (the ground
// at the feet) keeps its fade. The matte (refineMatte) snaps the outline to the picture.
void completeByDepth(DepthSubject& focus) {
    const cv::Mat& rel = focus.rel;
    const int side = std::max(rel.cols, rel.rows);
    cv::Mat smooth;
    cv::GaussianBlur(rel, smooth, cv::Size(0, 0), std::max(1.0, side * 0.005));
    const cv::Mat standOut = rowStandOut(smooth);
    const cv::Mat inReach = (rel > -kFocusFarPiece) & (rel < kStandNear);
    cv::Mat stands = (standOut > kStandOut) & inReach;
    // Only the standing-out parts joined to what is in focus.
    keepTouching(stands, focus.mask);
    // A thing seen at an angle (a cup from above) runs away from the camera, and its far end
    // stands out from what is beside it less and less, down to where it stands on the table
    // at the table's distance. That end continues the subject: it stands out a little
    // (kContinueStandOut), and it is reached from the subject without crossing a jump in
    // distance, so it lies inside the subject's own outline. Where it is already in the depth of
    // field but fading out (its middle), it is raised too.
    const cv::Mat reached = focus.mask | stands;
    // Only behind the focus: the far end. (Nearer parts that stand out are kStandOut's; letting
    // this reach them too took in a crate's front through a patch of table in some viewfinder
    // frames and not in others.)
    const cv::Mat continues =
        (standOut > kContinueStandOut) & (rel > -kContinueFar) & (rel < 0) & ~focus.jump & ~stands;
    // The continuing pieces next to the subject: the parts of both together that hold some of it.
    cv::Mat grown = continues | reached;
    keepTouching(grown, reached);
    grown &= continues;
    const bool continued = cv::countNonZero(grown) >= kGrowMinArea * grown.total();
    const bool standing = cv::countNonZero(stands) >= kGrowMinArea * stands.total();
    if (!standing && !continued) return;
    const double ease = std::max(2.0, side * kFocusEaseFrac * 0.5);

    if (standing) {
        cleanMask(stands, {}, kNetHoleFrac, false, 0.0);
        focus.mask |= stands;
        cv::Mat soft;
        stands.convertTo(soft, CV_32F, 1.0 / 255.0);
        cv::GaussianBlur(soft, soft, cv::Size(0, 0), ease);
        // Full strength over the whole part (the blur only softens its outline, which the matte
        // refines anyway).
        soft = cv::min(soft * 2.0, 1.0);
        focus.falloff = cv::max(focus.falloff, soft);
    }
    if (continued) {
        // Its strength grows with how much it stands out, up to full at kContinueFull: a part
        // near kContinueStandOut (a crate's front behind the bottles in it) then changes a
        // little between viewfinder frames instead of being sharp in one and blurred in the
        // next.
        focus.mask |= grown;
        cv::Mat weight = (standOut - kContinueStandOut) * (1.0 / (kContinueFull - kContinueStandOut));
        weight = cv::min(cv::max(weight, 0.0), 1.0);
        weight.setTo(0, ~grown);
        cv::GaussianBlur(weight, weight, cv::Size(0, 0), ease * 0.5);
        focus.falloff = cv::max(focus.falloff, weight);
    }
}

// The network's people mask without what lies far behind the faces (see kPeopleTrimFar).
// fg: 0/255 at the segmentation size, faces in its pixels. Returns whether it changed.
bool trimPeopleByDepth(cv::Mat& fg, const cv::Mat& disparity, const std::vector<cv::Rect>& faces) {
    if (faces.empty() || disparity.empty()) return false;
    const cv::Size seg = fg.size();
    cv::Mat d;
    cv::resize(disparity, d, seg, 0, 0, cv::INTER_CUBIC);
    std::vector<float> all(d.begin<float>(), d.end<float>());
    const float far = percentileOf(all, kDepthFarPercentile);
    const float near = percentileOf(all, 1.0 - kDepthFarPercentile);
    // The farthest face sets the distance: everyone photographed stays.
    float faceDisp = std::numeric_limits<float>::max();
    for (const auto& f : faces) {
        const cv::Rect inner = innerFace(f) & cv::Rect(0, 0, seg.width, seg.height);
        if (inner.area() < 16) continue;
        cv::Mat patch = d(inner).clone();
        std::vector<float> v(patch.begin<float>(), patch.end<float>());
        faceDisp = std::min(faceDisp, percentileOf(v, 0.5));
    }
    if (faceDisp == std::numeric_limits<float>::max()) return false;
    const float range = faceDisp - far;
    if (range <= 0 || range < kDepthMinSpread * (near - far)) return false;

    const int side = std::max(seg.width, seg.height);
    const int band = std::max(2, cvRound(side * kPeopleTrimBandFrac));
    cv::Mat nearest;
    cv::dilate(d, nearest, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(2 * band + 1, 2 * band + 1)));
    const cv::Mat behind = nearest < faceDisp - static_cast<float>(kPeopleTrimFar) * range;
    const int removed = cv::countNonZero(fg & behind);
    const int total = cv::countNonZero(fg);
    if (removed == 0 || removed > kPeopleTrimMax * total) return false;
    fg.setTo(0, behind);
    cleanMask(fg, faces, kNetHoleFrac, true, kNetKeepArea);
    return true;
}

// Intersection over union of two 0/255 masks of the same size.
double maskAgreement(const cv::Mat& a, const cv::Mat& b) {
    const int both = cv::countNonZero(a & b);
    const int either = cv::countNonZero(a | b);
    return either > 0 ? static_cast<double>(both) / either : 0.0;
}

// The background blurred by distance: kBlurLevels disc blurs from minShare of maxRadius
// (farness 0) to all of it (farness 1), blended per pixel by farness (CV_32F at the stack's
// size).
cv::Mat gradedLensBlur(const cv::Mat& stack, const cv::Mat& farness, float maxRadius, double minShare) {
    std::vector<cv::Mat> levels;
    for (int k = 0; k < kBlurLevels; ++k) {
        const double share = minShare + (1.0 - minShare) * k / (kBlurLevels - 1);
        levels.push_back(lensBlur(stack, static_cast<float>(maxRadius * share)));
    }
    cv::Mat out(stack.size(), CV_8UC3);
    for (int r = 0; r < out.rows; ++r) {
        const float* f = farness.ptr<float>(r);
        auto* dst = out.ptr<cv::Vec3b>(r);
        for (int x = 0; x < out.cols; ++x) {
            const float v = std::clamp(f[x], 0.f, 1.f) * (kBlurLevels - 1);
            const int i = std::min(static_cast<int>(v), kBlurLevels - 2);
            const float t = v - i;
            const cv::Vec3b& p = levels[static_cast<size_t>(i)].ptr<cv::Vec3b>(r)[x];
            const cv::Vec3b& q = levels[static_cast<size_t>(i) + 1].ptr<cv::Vec3b>(r)[x];
            for (int k = 0; k < 3; ++k) dst[x][k] = cv::saturate_cast<uint8_t>(p[k] + (q[k] - p[k]) * t);
        }
    }
    return out;
}

// ---------------------------------------------------------------------------
// Grain
// ---------------------------------------------------------------------------

// Robust sensor-noise estimate (Immerkaer's operator with a median instead of a mean,
// so edges barely matter) on a full-resolution center crop.
double estimateNoise(const cv::Mat& rgba) {
    const int cw = std::min(rgba.cols, 1024);
    const int ch = std::min(rgba.rows, 1024);
    if (cw < 16 || ch < 16) return 0.0;
    const cv::Rect crop((rgba.cols - cw) / 2, (rgba.rows - ch) / 2, cw, ch);
    cv::Mat gray;
    cv::cvtColor(rgba(crop), gray, cv::COLOR_RGBA2GRAY);
    const cv::Mat k = (cv::Mat_<float>(3, 3) << 1, -2, 1, -2, 4, -2, 1, -2, 1);
    cv::Mat resp;
    cv::filter2D(gray, resp, CV_32F, k);
    std::vector<float> v;
    v.reserve(static_cast<size_t>((cw - 2) * (ch - 2)));
    for (int r = 1; r < ch - 1; ++r) {
        const float* p = resp.ptr<float>(r);
        for (int c = 1; c < cw - 1; ++c) v.push_back(std::fabs(p[c]));
    }
    auto mid = v.begin() + static_cast<long>(v.size() / 2);
    std::nth_element(v.begin(), mid, v.end());
    // |N(0, 6 sigma)| has median 0.6745 * 6 sigma (the kernel's L2 norm is 6).
    return *mid / (0.6745 * 6.0);
}

}  // namespace

void renderBokeh(cv::Mat& rgba, const std::vector<cv::Rect2f>& faces, float strength,
                 Stats* stats, cv::Mat* alphaOut, const cv::Mat* subjectProb, const cv::Mat* disparity,
                 const cv::Point2f* focusPoint) {
    CV_Assert(rgba.type() == CV_8UC4 && !rgba.empty());
    const cv::Size full = rgba.size();
    strength = std::clamp(strength, 0.1f, 2.5f);

    // 1. Subject mask at the segmentation resolution: the segmentation network's when it
    //    found the person, else face-seeded GrabCut.
    const cv::Size segSize = fitLongSide(full, kSegSide);
    const cv::Mat segRgb = resizedRgb(rgba, segSize);
    std::vector<cv::Rect> faceRects;
    for (const auto& f : faces) {
        const cv::Rect px = toPixels(f, segSize);
        if (px.width >= 4 && px.height >= 4) faceRects.push_back(px);
    }
    cv::Mat fg;
    const bool haveDepth = disparity && !disparity->empty();
    bool facesIgnored = false;
    if (subjectProb && !subjectProb->empty()) {
        CV_Assert(subjectProb->type() == CV_32F);
        fg = networkMask(*subjectProb, segSize, faceRects);
        // A face the person network does not mark is most likely not a person's: a dog's face
        // or a pattern on a shelf. Seeding GrabCut from it keeps the wrong thing sharp (the
        // shelf beside a dog, with the dog's head blurred), so with depth the photo is treated
        // as faceless and the subject is found by distance. Without depth, GrabCut as before.
        if (fg.empty() && !faceRects.empty() && haveDepth) {
            facesIgnored = true;
            faceRects.clear();
            fg = networkMask(*subjectProb, segSize, faceRects);
        }
    }
    bool trimmed = false;
    if (!fg.empty() && !faceRects.empty() && disparity && !disparity->empty()) {
        CV_Assert(disparity->type() == CV_32F);
        trimmed = trimPeopleByDepth(fg, *disparity, faceRects);
    }
    // No face to confirm a person: the subject is what is at the distance in focus (see
    // kFocusCenterSigma). The network's guess sets that distance and is merged in when the
    // depth of field there covers much the same area; otherwise it is dropped.
    DepthSubject focus;
    double agreement = -1.0;
    bool network = !fg.empty();
    if (faceRects.empty() && disparity && !disparity->empty()) {
        CV_Assert(disparity->type() == CV_32F);
        // A held tap on something the network did not mark (a dog beside a person seen from
        // behind) is what the photographer wants sharp: its guess is not tried then.
        bool guessCoversTap = true;
        if (network && focusPoint) {
            const cv::Rect spot = tapWindow(*focusPoint, segSize);
            guessCoversTap = spot.area() > 0 && cv::countNonZero(fg(spot)) * 2 > spot.area();
        }
        if (network && guessCoversTap) {
            focus = subjectByDepth(*disparity, segSize, &fg);
            agreement = focus.mask.empty() ? 0.0 : maskAgreement(fg, focus.mask);
            if (agreement >= kNetDepthAgreement) {
                mergeGuess(focus, fg, segRgb);
            } else {
                focus = {};
            }
        }
        if (focus.mask.empty()) {
            focus = subjectByDepth(*disparity, segSize, nullptr, focusPoint);
            if (!focus.mask.empty()) network = false;
        }
    }
    const bool byDepth = !focus.mask.empty();
    if (byDepth) {
        completeByDepth(focus);
        fg = focus.mask;
    }
    if (!network && !byDepth) {
        fg = segmentSubject(segRgb, faceRects);
        std::vector<cv::Rect> seeds = faceRects;
        if (seeds.empty()) {
            seeds.emplace_back(segSize.width * 2 / 5, segSize.height * 2 / 5, segSize.width / 5, segSize.height / 5);
        }
        cleanMask(fg, seeds, kHoleFrac, false, 0.0);
    }

    // 2. Edge-aware matte.
    const cv::Size matteSize = fitLongSide(full, kMatteSide);
    cv::Mat alpha8 = refineMatte(segRgb, fg, resizedRgb(rgba, matteSize));
    if (byDepth) {
        cv::Mat falloff;
        cv::resize(focus.falloff, falloff, matteSize, 0, 0, cv::INTER_LINEAR);
        cv::multiply(alpha8, falloff, alpha8, 1.0, CV_8U);
    }

    // 3. Lens blur of the background: graded by distance when there is usable depth (the
    //    full radius at the far end, less for what is nearer the subject), else the full
    //    radius everywhere.
    const cv::Size blurSize = fitLongSide(full, kBlurSide);
    const float radius = static_cast<float>(std::max(blurSize.width, blurSize.height) * kRadiusFrac * strength);
    const cv::Mat stack = lensStack(rgba, blurSize, alpha8);
    cv::Mat farness;
    if (disparity && !disparity->empty()) {
        CV_Assert(disparity->type() == CV_32F);
        farness = backgroundFarness(*disparity, alpha8, blurSize, false, byDepth ? &focus.scale : nullptr);
    }
    const bool graded = !farness.empty();
    const cv::Mat blurred = graded ? gradedLensBlur(stack, farness, radius, byDepth ? kFocusMinBlur : kDepthMinBlur)
                                   : lensBlur(stack, radius);

    // 4. Grain so the blurred background matches the sharp subject's texture.
    const double sigma = std::min(estimateNoise(rgba), 6.0);
    cv::Mat noise;
    if (sigma >= 0.6) {
        noise.create(kNoiseTile, kNoiseTile, CV_32F);
        cv::RNG rng(0x5eed);
        rng.fill(noise, cv::RNG::NORMAL, 0.0, sigma);
    }

    // 5. Blend at full resolution (8-bit intermediates keep memory low).
    cv::Mat bgFull, alphaFull;
    cv::resize(blurred, bgFull, full, 0, 0, cv::INTER_LINEAR);
    cv::resize(alpha8, alphaFull, full, 0, 0, cv::INTER_LINEAR);
    for (int r = 0; r < full.height; ++r) {
        uint8_t* dst = rgba.ptr<uint8_t>(r);
        const uint8_t* bg = bgFull.ptr<uint8_t>(r);
        const uint8_t* a = alphaFull.ptr<uint8_t>(r);
        const float* n = noise.empty() ? nullptr : noise.ptr<float>(r % kNoiseTile);
        for (int c = 0; c < full.width; ++c) {
            const int al = a[c];
            if (al == 255) continue;
            const float fa = al * (1.f / 255.f);
            const float fb = 1.f - fa;
            const float grain = n ? n[c % kNoiseTile] : 0.f;
            for (int k = 0; k < 3; ++k) {
                const float v = dst[c * 4 + k] * fa + (bg[c * 3 + k] + grain) * fb;
                dst[c * 4 + k] = cv::saturate_cast<uint8_t>(v);
            }
            dst[c * 4 + 3] = 255;
        }
    }

    if (stats) {
        stats->faces = static_cast<int>(faceRects.size());
        stats->network = network;
        stats->byDepth = byDepth;
        stats->networkDepthAgreement = agreement;
        stats->trimmed = trimmed;
        stats->facesIgnored = facesIgnored;
        stats->graded = graded;
        stats->noiseSigma = sigma;
        stats->subjectArea = cv::mean(alpha8)[0] / 255.0;
    }
    if (alphaOut) alpha8.copyTo(*alphaOut);
}

// One cell of frameMotion's grid: its Lucas-Kanade motion estimate (thumbnail pixels, from
// `prev` to `cur`) and its frame difference over its contrast (`jump`, roughly the pixels
// moved when that is too far for the estimate).
struct CellFlow {
    double vx, vy, jump;
};

// The grid cells of two thumbnails (CV_32F, same size) with texture enough to tell motion.
static std::vector<CellFlow> cellFlows(const cv::Mat& cur, const cv::Mat& prev, int grid) {
    const int tw = cur.cols, th = cur.rows;
    cv::Mat dt = cur - prev;
    dt -= cv::mean(dt)[0];  // exposure changes are not motion
    const cv::Mat mid = 0.5 * (cur + prev);
    cv::Mat dx, dy;
    cv::Sobel(mid, dx, CV_32F, 1, 0, 1, 0.5);
    cv::Sobel(mid, dy, CV_32F, 0, 1, 1, 0.5);
    std::vector<CellFlow> out;
    for (int gy = 0; gy < grid; ++gy) {
        for (int gx = 0; gx < grid; ++gx) {
            const cv::Rect cell(1 + gx * (tw - 2) / grid, 1 + gy * (th - 2) / grid, (tw - 2) / grid, (th - 2) / grid);
            double sxx = 0, sxy = 0, syy = 0, sxt = 0, syt = 0, absT = 0, absG = 0;
            for (int y = cell.y; y < cell.y + cell.height; ++y) {
                const float* px = dx.ptr<float>(y);
                const float* py = dy.ptr<float>(y);
                const float* pt = dt.ptr<float>(y);
                for (int x = cell.x; x < cell.x + cell.width; ++x) {
                    sxx += px[x] * px[x];
                    sxy += px[x] * py[x];
                    syy += py[x] * py[x];
                    sxt += px[x] * pt[x];
                    syt += py[x] * pt[x];
                    absT += std::fabs(pt[x]);
                    absG += std::sqrt(px[x] * px[x] + py[x] * py[x]);
                }
            }
            const double n = cell.area();
            if (absG / n < kMotionMinContrast) continue;  // a blank wall says nothing either way
            // Lucas-Kanade, regularized so that a cell with contrast in one direction only
            // reports the motion across it rather than noise along it.
            const double reg = 0.5 * n;
            const double a = sxx + reg, d = syy + reg, det = a * d - sxy * sxy;
            out.push_back({(-sxt * d + syt * sxy) / det, (-syt * a + sxt * sxy) / det, absT / absG});
        }
    }
    return out;
}

// The median of `v` (not empty; reordered).
static double medianOf(std::vector<double>& v) {
    const auto mid = v.begin() + static_cast<long>(v.size() / 2);
    std::nth_element(v.begin(), mid, v.end());
    double m = *mid;
    if (v.size() % 2 == 0) m = 0.5 * (m + *std::max_element(v.begin(), mid));
    return m;
}

// frameMotion's `shift`: how far the picture as a whole moved from `prev` to `cur`, in long
// sides, NaN when unknown. The cells' estimates only reach about a pixel of the thumbnail (half
// a long side per second at 30 fps, which a hand's shake at 2x zoom exceeds), so a phase
// correlation of the whole thumbnails gives the coarse shift first; the previous thumbnail is
// moved by it, and the median of the cells' estimates of what remains refines it (the phase
// correlation alone is biased towards whole pixels, which loses a slow pan's tenths of a pixel).
// The median, not the mean: a hand's shake moves every cell alike, a person walking through
// a few.
static cv::Point2f pictureShift(const cv::Mat& cur, const cv::Mat& prev, const std::vector<CellFlow>& unmoved,
                                int grid) {
    constexpr float kUnknown = std::numeric_limits<float>::quiet_NaN();
    constexpr double kCoarseMinPx = 0.5, kCoarseMinResponse = 0.05;
    cv::Mat window;
    cv::createHanningWindow(window, cur.size(), CV_32F);
    double response = 0;
    // phaseCorrelate(a, b) is the shift that takes a to b. It is given copies: OpenCV's applies
    // the window to its inputs in place, which spoiled the thumbnail kept for the next frame.
    const cv::Point2d coarse = cv::phaseCorrelate(prev.clone(), cur.clone(), window, &response);
    const bool useCoarse = response >= kCoarseMinResponse && std::hypot(coarse.x, coarse.y) >= kCoarseMinPx &&
                           std::fabs(coarse.x) < cur.cols / 4.0 && std::fabs(coarse.y) < cur.rows / 4.0;
    std::vector<CellFlow> moved;
    if (useCoarse) {
        cv::Mat shifted;
        const cv::Mat m = (cv::Mat_<double>(2, 3) << 1, 0, coarse.x, 0, 1, coarse.y);
        cv::warpAffine(prev, shifted, m, prev.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
        moved = cellFlows(cur, shifted, grid);
    }
    const std::vector<CellFlow>& cells = useCoarse ? moved : unmoved;
    std::vector<double> xs, ys;
    for (const CellFlow& c : cells) {
        if (c.jump > kMotionJump) continue;  // still too far for the estimate
        xs.push_back(c.vx);
        ys.push_back(c.vy);
    }
    if (xs.size() < 3 || 2 * xs.size() < cells.size()) return {kUnknown, kUnknown};
    const double side = std::max(cur.cols, cur.rows);
    const cv::Point2d base = useCoarse ? coarse : cv::Point2d();
    return {static_cast<float>((base.x + medianOf(xs)) / side), static_cast<float>((base.y + medianOf(ys)) / side)};
}

float frameMotion(const cv::Mat& rgba, std::vector<float>& state, cv::Point2f* shift) {
    CV_Assert(rgba.type() == CV_8UC4);
    constexpr int kSide = 64, kGrid = 4;
    constexpr float kUnknown = std::numeric_limits<float>::quiet_NaN();
    if (shift) *shift = {kUnknown, kUnknown};
    if (rgba.cols < kSide || rgba.rows < kSide) return -1.f;
    const int tw = rgba.cols >= rgba.rows ? kSide : std::max(8, kSide * rgba.cols / rgba.rows);
    const int th = rgba.cols >= rgba.rows ? std::max(8, kSide * rgba.rows / rgba.cols) : kSide;
    cv::Mat small, gray, cur;
    cv::resize(rgba, small, cv::Size(tw, th), 0, 0, cv::INTER_AREA);
    cv::cvtColor(small, gray, cv::COLOR_RGBA2GRAY);
    gray.convertTo(cur, CV_32F);
    cv::GaussianBlur(cur, cur, cv::Size(3, 3), 0);

    const size_t count = static_cast<size_t>(tw) * static_cast<size_t>(th);
    const bool hasPrevious = state.size() == count + 2 && static_cast<int>(state[0]) == tw && static_cast<int>(state[1]) == th;
    float moved = -1.f;
    if (hasPrevious) {
        const cv::Mat prev(th, tw, CV_32F, state.data() + 2);
        const std::vector<CellFlow> cells = cellFlows(cur, prev, kGrid);
        moved = 0.f;
        for (const CellFlow& c : cells) {
            double v = std::hypot(c.vx, c.vy);
            // Too far for that estimate (it assumes a pixel or less): the plain frame
            // difference relative to the local contrast, roughly the pixels moved.
            if (c.jump > kMotionJump) v = std::max(v, c.jump);
            moved = std::max(moved, static_cast<float>(v / std::max(tw, th)));
        }
        if (shift) *shift = pictureShift(cur, prev, cells, kGrid);
    }
    state.resize(count + 2);
    state[0] = static_cast<float>(tw);
    state[1] = static_cast<float>(th);
    for (int y = 0; y < th; ++y) {
        std::copy(cur.ptr<float>(y), cur.ptr<float>(y) + tw, state.begin() + 2 + static_cast<long>(y) * tw);
    }
    return moved;
}

cv::Mat previewFarness(const cv::Mat& subjectProb, const cv::Mat& disparity, cv::Size frameSize,
                       const PreviewFocus* focus) {
    CV_Assert(subjectProb.type() == CV_32F && !subjectProb.empty());
    if (disparity.empty()) return {};
    CV_Assert(disparity.type() == CV_32F);
    const cv::Size size = fitLongSide(frameSize, kPreviewFarnessWork);
    cv::Mat prob, subject8;
    cv::resize(subjectProb, prob, size, 0, 0, cv::INTER_LINEAR);
    prob.convertTo(subject8, CV_8U, 255.0);
    // A subject found by distance brings its scale, as in renderBokeh: the farness starts at
    // the edge of the depth of field.
    const bool byDepth = focus && focus->range > 0;
    const DepthScale scale{byDepth ? focus->disparity : 0.f, byDepth ? focus->range : 0.f,
                           static_cast<float>(kFocusEdge)};
    const cv::Mat farness = backgroundFarness(disparity, subject8, size, true, byDepth ? &scale : nullptr);
    if (farness.empty()) return {};
    cv::Mat small;
    cv::resize(farness, small, fitLongSide(size, kPreviewFarnessSide), 0, 0, cv::INTER_AREA);
    return small;
}

cv::Mat previewSubject(const cv::Mat& rgba, const cv::Mat& subjectProb, const cv::Mat& disparity,
                       const std::vector<cv::Rect2f>& faces, PreviewFocus* memory, PreviewChoice* choice) {
    CV_Assert(rgba.type() == CV_8UC4 && !rgba.empty());
    const float previous = memory ? memory->level : -1.f;
    if (memory) *memory = {};
    PreviewChoice unused;
    PreviewChoice& chosen = choice ? *choice : unused;
    chosen = {};
    chosen.previous = previous;
    if (disparity.empty()) return {};
    CV_Assert(disparity.type() == CV_32F);
    // As renderBokeh does without a face, at the overlay's mask size.
    const cv::Size segSize = fitLongSide(rgba.size(), kPreviewMaskSide);
    if (subjectProb.empty()) {
        if (!faces.empty()) return {};
    } else {
        CV_Assert(subjectProb.type() == CV_32F);
    }
    // With faces the photo uses the person network when it marks the main one; only faces it
    // does not back up (renderBokeh's facesIgnored) leave the subject to the depth.
    if (!faces.empty()) {
        std::vector<cv::Rect> faceRects;
        for (const auto& f : faces) {
            const cv::Rect px = toPixels(f, segSize);
            if (px.width >= 2 && px.height >= 2) faceRects.push_back(px);
        }
        if (faceRects.empty() || !networkMask(subjectProb, segSize, faceRects).empty()) {
            chosen.person = true;
            return {};
        }
    }
    cv::Mat fg;
    if (!subjectProb.empty()) fg = networkMask(subjectProb, segSize, {});
    // The network's guess, when the depth of field at its distance covers much the same area.
    DepthSubject guessed;
    if (!fg.empty()) {
        guessed = subjectByDepth(disparity, segSize, &fg);
        chosen.agreement = guessed.mask.empty() ? 0.f : static_cast<float>(maskAgreement(fg, guessed.mask));
        if (chosen.agreement < kNetDepthAgreement) guessed = {};
        chosen.guess = guessed.level;
    }
    // The vote, noted for the log.
    const auto vote = [&](float stay) {
        DepthSubject voted = subjectByDepth(disparity, segSize, nullptr, nullptr, stay);
        chosen.vote = voted.level;
        chosen.rival = voted.rival;
        chosen.rivalScore = voted.rivalScore;
        return voted;
    };
    const auto stays = [previous](const DepthSubject& s) {
        return !s.mask.empty() && std::fabs(s.level - previous) <= kFocusStayTol;
    };
    DepthSubject focus;
    bool network = false;
    if (previous < 0) {
        // Nothing to go by: as the photo decides.
        network = !guessed.mask.empty();
        focus = network ? guessed : vote(-1.f);
    } else if (stays(guessed)) {
        network = true;
        focus = guessed;
    } else {
        // The guess is elsewhere (or gone): what the vote finds, leaning towards the previous
        // focus. If that is elsewhere too, the scene has changed, and the guess counts again.
        focus = vote(previous);
        if (!stays(focus) && !guessed.mask.empty()) {
            network = true;
            focus = guessed;
        }
    }
    if (focus.mask.empty()) return {};
    if (network) mergeGuess(focus, fg, resizedRgb(rgba, segSize));
    completeByDepth(focus);
    if (memory) *memory = {focus.level, focus.scale.subject, focus.scale.range};
    cv::Mat subject;
    focus.mask.convertTo(subject, CV_32F, 1.0 / 255.0);
    subject = subject.mul(focus.falloff);
    chosen.level = focus.level;
    chosen.network = network;
    chosen.kept = static_cast<float>(cv::countNonZero(subject > 0.5)) / static_cast<float>(subject.total());
    return subject;
}

void renderPreviewOverlay(const cv::Mat& rgba, const cv::Mat& subjectProb, float strength, cv::Mat& overlay,
                          const cv::Mat* farness, bool byDepth) {
    CV_Assert(rgba.type() == CV_8UC4 && !rgba.empty());
    CV_Assert(subjectProb.type() == CV_32F && !subjectProb.empty());
    CV_Assert(overlay.type() == CV_8UC4 && overlay.size() == rgba.size());
    const cv::Size size = rgba.size();
    strength = std::clamp(strength, 0.1f, 2.5f);
    const bool graded = farness && !farness->empty();
    if (graded) CV_Assert(farness->type() == CV_32F);

    // Opacity, worked out small (it is smooth, and the frame may be several times larger):
    // the background share per pixel, a soft decision around the network's 0.5, with a
    // feathered edge (see kPreviewFeatherFrac). A subject found by distance is no probability:
    // where it is between 0 and 1 the photo fades it out (the table running away from the
    // thing on it), and a decision around 0.5 drew a line across the viewfinder there.
    const cv::Size maskSize = fitLongSide(size, kPreviewMaskSide);
    cv::Mat prob;
    cv::resize(subjectProb, prob, maskSize, 0, 0, cv::INTER_LINEAR);
    cv::Mat background;
    if (byDepth) {
        background = 1.0 - cv::min(cv::max(prob, 0.0), 1.0);
    } else {
        cv::Mat t = cv::min(cv::max((prob - kPreviewLow) * (1.0 / (kPreviewHigh - kPreviewLow)), 0.0), 1.0);
        background = 1.0 - t.mul(t).mul(3.0 - 2.0 * t);
    }
    const double feather = std::max(0.8, kPreviewFeatherFrac * std::max(maskSize.width, maskSize.height));
    cv::Mat soft;
    cv::GaussianBlur(background, soft, cv::Size(0, 0), feather, feather, cv::BORDER_REPLICATE);
    cv::Mat u = cv::min(cv::max((soft - kPreviewFeatherLow) * (1.0 / (kPreviewFeatherHigh - kPreviewFeatherLow)), 0.0), 1.0);
    cv::Mat opacitySmall, opacity;
    cv::Mat(u.mul(u).mul(3.0 - 2.0 * u)).convertTo(opacitySmall, CV_8U, 255.0);
    cv::resize(opacitySmall, opacity, size, 0, 0, cv::INTER_LINEAR);

    // The blur: a Gaussian with kPreviewStrength of the spread of the capture's disc (radius r
    // -> standard deviation r / 2), on the 8-bit frame as it is. It is too faint for the
    // subject's colors to reach the opaque part of the feather, so they are not masked out of
    // it as they are for the photo. Graded by distance like the capture (gradedLensBlur): a
    // copy at kDepthMinBlur of that spread (kFocusMinBlur outside a depth of field, where the
    // farness starts at 0) and one at all of it, mixed per pixel by farness; without farness,
    // the full spread everywhere.
    const double sigma =
            std::max(0.6, 0.5 * kRadiusFrac * std::max(size.width, size.height) * strength * kPreviewStrength);
    cv::Mat rgb, farBlur, nearBlur, far;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    cv::GaussianBlur(rgb, farBlur, cv::Size(0, 0), sigma, sigma, cv::BORDER_REFLECT);
    if (graded) {
        const double s = std::max(0.5, sigma * (byDepth ? kFocusMinBlur : kDepthMinBlur));
        cv::GaussianBlur(rgb, nearBlur, cv::Size(0, 0), s, s, cv::BORDER_REFLECT);
        cv::Mat farSmall;
        farness->convertTo(farSmall, CV_8U, 255.0);
        cv::resize(farSmall, far, size, 0, 0, cv::INTER_LINEAR);
    }

    for (int r = 0; r < size.height; ++r) {
        const uint8_t* a = opacity.ptr<uint8_t>(r);
        const uint8_t* f = graded ? far.ptr<uint8_t>(r) : nullptr;
        const uint8_t* p = farBlur.ptr<uint8_t>(r);
        const uint8_t* q = graded ? nearBlur.ptr<uint8_t>(r) : nullptr;
        uint8_t* dst = overlay.ptr<uint8_t>(r);
        for (int x = 0; x < size.width; ++x) {
            const int alpha = a[x];
            for (int k = 0; k < 3; ++k) {
                // Near and far copies mixed by farness, then premultiplied by alpha.
                int v = p[x * 3 + k];
                if (f) v = (q[x * 3 + k] * (255 - f[x]) + v * f[x] + 127) / 255;
                dst[x * 4 + k] = static_cast<uint8_t>((v * alpha + 127) / 255);
            }
            dst[x * 4 + 3] = static_cast<uint8_t>(alpha);
        }
    }
}

}  // namespace portrait
