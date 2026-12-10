// Replay and injection checks. Heuristics, not decisions on their own: the presentation attack
// and deepfake models carry most of the weight (ADR-0022; model card core-signal-checks).
#include <algorithm>
#include <cmath>

#include "core.hpp"

namespace fr {

namespace {
constexpr double kReplayFloor = 0.3;   // |correlation| below this is ordinary noise
constexpr double kReplaySpan = 0.5;    // and from floor + span up it is a replay
constexpr double kRegularCv = 1e-4;    // frame intervals varying less than 0.01%
constexpr int kRegularMinIntervals = 20;
constexpr double kDuplicateShare = 0.2;
}  // namespace

float replay_score(const ColourTrace &face, const ColourTrace &background) {
    // Skin colour that changes in step with the background is a screen or the light, not blood.
    if (face.size() < 16 || background.size() != face.size()) return 0.0f;
    const std::vector<double> a = pos_signal(face), b = pos_signal(background);
    if (a.size() != b.size() || a.empty()) return 0.0f;
    double ma = 0, mb = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        ma += a[i];
        mb += b[i];
    }
    ma /= a.size();
    mb /= b.size();
    double ab = 0, aa = 0, bb = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        ab += (a[i] - ma) * (b[i] - mb);
        aa += (a[i] - ma) * (a[i] - ma);
        bb += (b[i] - mb) * (b[i] - mb);
    }
    if (aa <= 1e-18 || bb <= 1e-18) return 0.0f;
    const double corr = std::fabs(ab / std::sqrt(aa * bb));
    return static_cast<float>(std::clamp((corr - kReplayFloor) / kReplaySpan, 0.0, 1.0));
}

void TimingCheck::add(int64_t timestamp_ns, uint64_t hash) {
    if (frames_ > 0) {
        if (timestamp_ns <= last_ns_) backwards_ = true;
        else intervals_.push_back(static_cast<double>(timestamp_ns - last_ns_));
        if (hash == last_hash_) ++duplicates_;
    }
    last_ns_ = timestamp_ns;
    last_hash_ = hash;
    ++frames_;
}

bool TimingCheck::suspicious() const {
    if (backwards_) return true;
    if (frames_ >= 10 && duplicates_ > kDuplicateShare * (frames_ - 1)) return true;
    if (static_cast<int>(intervals_.size()) >= kRegularMinIntervals) {
        double mean = 0;
        for (double v : intervals_) mean += v;
        mean /= intervals_.size();
        double var = 0;
        for (double v : intervals_) var += (v - mean) * (v - mean);
        var /= intervals_.size();
        if (mean > 0 && std::sqrt(var) / mean < kRegularCv) return true;
    }
    return false;
}

void TimingCheck::clear() { *this = TimingCheck(); }

}  // namespace fr
