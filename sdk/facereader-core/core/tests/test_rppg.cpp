#include <cmath>
#include <random>

#include "check.hpp"
#include "core.hpp"

namespace {
constexpr double kPi = 3.14159265358979323846;

struct Signal {
    double seconds = 1.2, fps = 30;
    double pulse = 0.006, hz = 1.2;   // relative change along the blood-volume direction
    double flicker = 0.0;             // brightness change, equal on all channels
    double noise = 0.0005;            // relative, per channel: sensor noise after averaging the skin area
    double drift = 0.03;              // relative, over the capture
    unsigned seed = 9;
};

fr::ColourTrace trace(const Signal &s) {
    std::mt19937 rng(s.seed);
    std::normal_distribution<double> n(0, s.noise);
    std::uniform_real_distribution<double> jitter(-0.0004, 0.0004);
    const double pbv[3] = {0.333, 0.777, 0.535}, base[3] = {190, 140, 120};
    fr::ColourTrace t;
    for (int k = 0; k < static_cast<int>(s.seconds * s.fps); ++k) {
        const double sec = k / s.fps + jitter(rng);
        const double wave = std::sin(2 * kPi * s.hz * sec), light = 1 + s.drift * sec / s.seconds;
        double c[3];
        for (int i = 0; i < 3; ++i)
            c[i] = base[i] * light * (1 + s.pulse * pbv[i] * wave + s.flicker * wave + n(rng));
        t.add(sec, {c[0], c[1], c[2]});
    }
    return t;
}
}  // namespace

TEST(a_pulse_under_noise_and_drift_scores_high_in_a_short_capture) {
    for (unsigned seed = 1; seed <= 5; ++seed) {
        Signal s;
        s.seed = seed;
        CHECK(fr::pulse_score(trace(s)) > 0.8f);
    }
}

TEST(a_pulse_is_found_at_any_resting_heart_rate) {
    for (double hz : {0.9, 1.2, 1.6, 2.2}) {
        Signal s;
        s.hz = hz;
        s.seconds = 2.0;
        CHECK(fr::pulse_score(trace(s)) > 0.8f);
    }
}

TEST(no_pulse_scores_low) {
    for (unsigned seed = 1; seed <= 20; ++seed) {
        Signal s;
        s.pulse = 0;
        s.seed = seed;
        CHECK(fr::pulse_score(trace(s)) < 0.3f);
    }
}

TEST(brightness_flicker_is_not_mistaken_for_a_pulse) {
    // A photo under a flickering light: every channel changes by the same share, which the
    // plane-orthogonal-to-skin projection cancels.
    Signal s;
    s.pulse = 0;
    s.flicker = 0.02;
    CHECK(fr::pulse_score(trace(s)) < 0.3f);
}

TEST(too_short_a_capture_scores_zero) {
    Signal s;
    s.seconds = 0.5;
    CHECK_EQ(fr::pulse_score(trace(s)), 0.0f);
}
