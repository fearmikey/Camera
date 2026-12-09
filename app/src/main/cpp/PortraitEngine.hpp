// Portrait background blur ("bokeh") built only on OpenCV core/imgproc, so it can be
// compiled and tested on a desktop host as well as in the app (see vision_jni.cpp).
//
// Pipeline: subject mask, either from a person-segmentation network's probability map
// (PortraitSegNet.cpp, passed in so this file stays free of the DNN module) confirmed by a
// face; or, with no face in the picture (a pet, a thing, a person seen from behind), whatever
// is at the distance in focus according to the depth network, merged with the segmentation's
// guess when the two mark much the same area; or, when neither is possible, face-seeded
// GrabCut (tight core / wide reach prior, a shoulder prior where clothes and background share
// colors, and a per-head pass with its own color models) -> hole filling + outline smoothing ->
// guided-filter matte refinement in a narrow edge band where color explains the edge
// -> lens-style disc blur in linear light with highlight bloom, graded by distance when a
// depth network's relative depth is passed in (PortraitDepthNet.cpp) -> grain matching ->
// full-resolution blend.
#pragma once

#include <opencv2/core.hpp>

#include <vector>

namespace portrait {

struct Stats {
    int faces = 0;            // faces used to seed (GrabCut) or confirm (network) the segmentation
    bool network = false;     // subjectProb made the subject mask (alone, or merged when byDepth is set too)
    bool byDepth = false;     // no face: the subject is what is at the distance in focus (disparity)
    // No face, both available: how much of the same area the network's person and the depth of
    // field at its distance cover (intersection over union; -1 when not compared). Below a half
    // the network's guess was dropped and the depth alone decided.
    double networkDepthAgreement = -1.0;
    bool trimmed = false;     // with faces: parts of the network's mask far behind them were dropped
    bool facesIgnored = false; // faces given, but the network did not mark the main one: with depth
                               // they were treated as no person's (a dog's face) and faces is 0
    bool graded = false;      // the blur was graded by distance from disparity (else uniform)
    double noiseSigma = 0.0;  // estimated sensor noise re-applied to the blurred background
    double subjectArea = 0.0; // fraction of the frame kept sharp
};

// Blurs the background of an RGBA (CV_8UC4) image in place.
//  faces    normalized (0..1) head boxes; empty -> the subject is found by distance when
//           disparity is given (see there), else a centered one is assumed.
//  strength blur amount: 1.0 ~ f/2.8, 2.0 ~ f/1.4 (PortraitAperture.blurStrength in
//           Kotlin); clamped to [0.1, 2.5].
//  alphaOut optional: receives the subject matte (CV_8UC1, matte resolution).
//  subjectProb optional: probability that each pixel is a person (CV_32F, 0..1, any size,
//           covering the whole frame; portrait::personProbability). Used as the subject
//           mask when it marks the main face. Without faces it is only a guess (it is a
//           people-only network, and as sure of a rooster's wing as of a person): see
//           disparity; without disparity it is used if it fills a few percent of the frame.
//           Otherwise GrabCut decides as if it were absent.
//  disparity optional: relative inverse depth (CV_32F, larger = nearer, any scale and
//           offset, any size, covering the whole frame; portrait::relativeDisparity). With
//           it the blur grows with a background pixel's distance from the subject: about a
//           third of `strength` at the subject's own distance (a floor, because estimated
//           depth can be wrong), all of it at the far end of this photo's background.
//           Ignored (uniform blur) when it shows no usable depth range.
//           Without faces it also says what the subject is: whatever is at the distance in
//           focus (that of subjectProb's guess when the depth of field there covers much the
//           same area, and the two are then merged; else the distance most of the middle of
//           the frame is at), sharp within a depth of field around it and fading out where
//           the distance changes gradually, as a lens renders the ground at a subject's feet.
//           With faces, the network's parts far behind them (ceiling-fan blades) are dropped;
//           faces the network does not mark are ignored, as no person's (Stats::facesIgnored).
//  focusPoint optional: a held tap (normalized, 0..1). Without faces the subject is what is
//           at that spot's distance and joined to it, instead of the middle of the frame's
//           (the network's guess still sets it when the guess covers the spot).
// Throws cv::Exception on OpenCV failure.
void renderBokeh(cv::Mat& rgba, const std::vector<cv::Rect2f>& faces, float strength,
                 Stats* stats = nullptr, cv::Mat* alphaOut = nullptr, const cv::Mat* subjectProb = nullptr,
                 const cv::Mat* disparity = nullptr, const cv::Point2f* focusPoint = nullptr);

// Live viewfinder preview of the effect, cheap enough to run on every analysis frame: fills
// `overlay` (CV_8UC4, the size of `rgba`) with a blurred copy of the small RGBA frame whose
// alpha is each pixel's background share, premultiplied (Android's bitmap layout). Drawn
// over the sharp camera preview it blurs the background and leaves the people as they are.
// The alpha is feathered around the people (a soft ramp, mostly outside them): the preview
// underneath is always a little newer than this frame, and a hard edge would show that.
//  subjectProb person probability for the frame (CV_32F, 0..1, any size).
//  strength    as for renderBokeh; the preview's blur is deliberately faint (under a third
//              of the photo's spread relative to the frame).
//  farness     optional: previewFarness of a recent frame seen the same way up. With it the
//              blur grows with distance as in the photo (about a third of the spread at the
//              subject's distance, all of it at the far end); without it (or when empty)
//              the whole background gets the full spread.
//  byDepth     subjectProb is previewSubject's (no face): it is used as it is, so the blur
//              comes in as gradually as that subject fades out where the distance slopes (a
//              table running away from the thing on it), as in the photo; the people-only
//              network's probability is a decision around 0.5 instead. The graded blur then
//              starts lower too, like the photo's outside a depth of field.
void renderPreviewOverlay(const cv::Mat& rgba, const cv::Mat& subjectProb, float strength, cv::Mat& overlay,
                          const cv::Mat* farness = nullptr, bool byDepth = false);

// The distance previewSubject put in focus, for previewFarness and for its own next call.
struct PreviewFocus {
    // Where that distance lies in the frame's depth range: 0 (far end) .. 1 (near end); under
    // 0 = none. Comparable between frames of the same scene, which the disparity itself (any
    // scale and offset per frame) is not.
    float level = -1.f;
    // The same in that frame's disparity: the distance in focus and the range from it to the
    // far end (0 = none).
    float disparity = 0.f;
    float range = 0.f;
};

// How previewSubject came to its subject, for the log and the harness: a blur that changes
// while nothing moves is one of these changing. Levels as PreviewFocus::level, under 0 = none.
struct PreviewChoice {
    float previous = -1.f;   // the focus it was given
    float guess = -1.f;      // focus of the network's guess, when the depth of field agrees with it
    float agreement = -1.f;  // that agreement (intersection over union; under 0 = no guess at all)
    float vote = -1.f;       // focus of the vote, when it was asked
    float rival = -1.f;      // the vote's best distance that is another thing than its winner
    float rivalScore = 0.f;  // and its score as a share of the winner's (1 = a tie)
    float level = -1.f;      // the focus taken
    bool network = false;    // the guess was taken
    bool person = false;     // no subject by depth: the person network backs a face
    float kept = 0.f;        // share of the frame kept sharp
};

// What grades the live preview's blur: how far the scene behind the people is from them, 0
// (their distance) .. 1 (the far end of this background), CV_32F, small and smooth. The
// depth under the people themselves is replaced by that of the background around them, so
// the map can be reused for later frames while they move (the depth network is too slow to
// run on every frame).
//  subjectProb person probability of the same frame (portrait::personProbability), or
//              previewSubject's result with its focus.
//  disparity   portrait::relativeDisparity of that frame.
//  frameSize   the frame's size (only its shape matters).
//  focus       optional: what previewSubject returned with that subject. The farness is then
//              measured from the edge of its depth of field, as the photo's is.
// Empty when the depth shows no usable range (see renderBokeh's disparity).
cv::Mat previewFarness(const cv::Mat& subjectProb, const cv::Mat& disparity, cv::Size frameSize,
                       const PreviewFocus* focus = nullptr);

// What the photo would keep sharp when nobody's face is in the frame (a pet, a thing): the
// subject found by distance as renderBokeh finds it without faces (subjectProb's guess merged
// when it agrees with the depth), 0..1 (CV_32F, the overlay's mask size), for
// renderPreviewOverlay's subjectProb in place of the people-only network's. Like the farness
// it comes from a frame some time back, so it only fits while the picture has not moved.
//  rgba        the frame (CV_8UC4).
//  subjectProb person probability of the same frame (may be empty).
//  disparity   portrait::previewDisparity of that frame.
//  faces       normalized head boxes found in that frame: with any, only when the network does
//              not mark the main one (the photo ignores such faces, see Stats::facesIgnored),
//              else empty.
//  focus       optional, in and out. In: the focus of the previous call for the same scene
//              (level under 0 = none). The photo finds its subject once; the viewfinder finds
//              it again every second or so, and where two things are about as good a subject
//              (the mug in the middle, the lamp behind it that the people-only network half
//              takes for a person) each run chose for itself, so the blur jumped between them
//              while nothing moved. With a previous focus, what is still at that distance
//              stays the subject: the network's guess is only taken when it is at that
//              distance, and the vote for the distance in the middle of the frame leans
//              towards it. When nothing is there any more, the choice is made afresh.
//              Out: this subject's focus (none when the result is empty).
//  choice      optional, out: how the subject was chosen.
// Empty when the depth shows no subject.
cv::Mat previewSubject(const cv::Mat& rgba, const cv::Mat& subjectProb, const cv::Mat& disparity,
                       const std::vector<cv::Rect2f>& faces = {}, PreviewFocus* focus = nullptr,
                       PreviewChoice* choice = nullptr);

// How far the picture moved between the previous frame given with this `state` and `rgba`
// (CV_8UC4, any size from 64 px), as a fraction of the frame's long side: the fastest-moving
// part of a 4 x 4 grid, so a person moving in front of a still room counts as much as the
// whole view panning. Divide by the time between the frames for a speed. The live preview is
// hidden while that is too fast for an overlay that is always a moment behind.
//  state  the caller's, kept between calls: the previous frame as a 64 px gray thumbnail
//         ({width, height, values...}, at most kFrameMotionStateSize floats). Empty or
//         zeroed = start over.
//  shift  optional, out: how far the picture as a whole moved, signed, in long sides (x to the
//         right, y down, in the frame's own orientation): the median of the grid's cells, so
//         a hand's shake back and forth adds up to nothing while a pan adds up. NaN when
//         unknown (no previous frame, too little texture, or a jump of more than about a
//         pixel of the 64 px thumbnail, about half a long side per second at 30 fps).
// Returns -1 when there is nothing to compare with (first frame, new frame shape, tiny frame).
float frameMotion(const cv::Mat& rgba, std::vector<float>& state, cv::Point2f* shift = nullptr);
constexpr int kFrameMotionStateSize = 2 + 64 * 64;

}  // namespace portrait
