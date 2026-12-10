#include <cmath>
#include <random>
#include <string>

#include "check.hpp"
#include "core.hpp"

namespace {
constexpr double kPi = 3.14159265358979323846;

fr::ColourTrace wave_trace(double amp, unsigned seed, double base_r, double base_g, double base_b) {
    std::mt19937 rng(seed);
    std::normal_distribution<double> n(0, 0.0005);
    fr::ColourTrace t;
    for (int k = 0; k < 36; ++k) {
        const double sec = k / 30.0, w = amp * std::sin(2 * kPi * 1.2 * sec);
        t.add(sec, {base_r * (1 + 0.333 * w + n(rng)), base_g * (1 + 0.777 * w + n(rng)), base_b * (1 + 0.535 * w + n(rng))});
    }
    return t;
}
}  // namespace

TEST(skin_colour_changing_with_the_background_reads_as_a_replay) {
    const fr::ColourTrace face = wave_trace(0.006, 1, 190, 140, 120);
    CHECK(fr::replay_score(face, wave_trace(0.006, 2, 90, 110, 140)) > 0.8f);
    CHECK(fr::replay_score(face, wave_trace(0.0, 3, 90, 110, 140)) < 0.2f);
    CHECK_EQ(fr::replay_score(face, fr::ColourTrace{}), 0.0f);  // no background seen: no opinion
    CHECK_NEAR(fr::liveness_score(0.9f, 0.5f), 0.45, 1e-6);
}

TEST(camera_timing_flags_injected_streams) {
    std::mt19937 rng(4);
    std::uniform_int_distribution<int64_t> jitter(-400000, 400000);
    fr::TimingCheck real, regular, backwards, repeated;
    for (int k = 0; k < 40; ++k) {
        const int64_t ts = 1000000000LL + k * 33333333LL;
        real.add(ts + jitter(rng), static_cast<uint64_t>(k));
        regular.add(ts, static_cast<uint64_t>(k));
        backwards.add(k == 20 ? ts - 50000000LL : ts + jitter(rng), static_cast<uint64_t>(k));
        repeated.add(ts + jitter(rng), static_cast<uint64_t>(k / 2));
    }
    CHECK(!real.suspicious());
    CHECK(regular.suspicious());
    CHECK(backwards.suspicious());
    CHECK(repeated.suspicious());
}

TEST(matching_and_calibration) {
    std::vector<float> a{3, 4, 0}, b{3, 4, 0}, c{0, 0, 2};
    fr::normalise(a);
    CHECK_NEAR(a[0], 0.6, 1e-6);
    CHECK_NEAR(fr::cosine(a, b), 1.0, 1e-6);
    CHECK_NEAR(fr::cosine(a, c), 0.0, 1e-6);
    CHECK(fr::calibrate(0.95f, 14, 0.55f) > 0.99f);
    CHECK(fr::calibrate(0.10f, 14, 0.55f) < 0.01f);
    CHECK(fr::calibrate(0.6f, 14, 0.55f) < fr::calibrate(0.7f, 14, 0.55f));
    CHECK_EQ(fr::calibrate(NAN, 14, 0.55f), 0.0f);
}

TEST(the_template_blob_round_trips_and_refuses_anything_else) {
    std::vector<float> e(128);
    for (size_t i = 0; i < e.size(); ++i) e[i] = static_cast<float>(std::sin(i * 0.37));
    std::vector<uint8_t> blob = fr::encode_template("fr-test-1.0.0", e);
    std::vector<float> back;
    CHECK(fr::decode_template(blob.data(), blob.size(), "fr-test-1.0.0", 128, &back));
    CHECK(back == e);
    CHECK(!fr::decode_template(blob.data(), blob.size(), "fr-test-2.0.0", 128, &back));  // new models: enrol again
    CHECK(back.empty());
    CHECK(!fr::decode_template(blob.data(), blob.size(), "fr-test-1.0.0", 256, &back));
    CHECK(!fr::decode_template(blob.data(), blob.size() - 1, "fr-test-1.0.0", 128, &back));
    std::vector<uint8_t> bad = blob;
    bad[0] = 'X';
    CHECK(!fr::decode_template(bad.data(), bad.size(), "fr-test-1.0.0", 128, &back));
    const uint32_t nan_bits = 0x7fc00000u;
    for (int i = 0; i < 4; ++i) bad[blob.size() - 4 + i] = static_cast<uint8_t>(nan_bits >> (8 * i));
    bad[0] = 'F';
    CHECK(!fr::decode_template(bad.data(), bad.size(), "fr-test-1.0.0", 128, &back));
    fr::wipe(blob);
    CHECK(blob.empty());
}

TEST(configuration_can_only_be_stricter_than_the_floors) {
    fr_config c;
    fr_config_default(&c);
    c.min_match = 0.1f;
    c.min_liveness = NAN;
    c.max_deepfake = 0.9f;
    const fr::Thresholds t = fr::effective(c, false);
    CHECK_NEAR(t.min_match, fr::kFloors.min_match, 1e-6);
    CHECK_NEAR(t.min_liveness, 1.0, 1e-6);  // nonsense is as strict as possible
    CHECK_NEAR(t.max_deepfake, fr::kFloors.max_deepfake, 1e-6);
    fr_config_default(&c);
    const fr::Thresholds up = fr::effective(c, true);
    CHECK_NEAR(up.min_liveness, 0.95, 1e-6);
    CHECK_NEAR(up.min_rppg, 0.70, 1e-6);
    CHECK_NEAR(up.max_deepfake, 0.05, 1e-6);
}
