// The whole check through the C interface, with synthetic scenes and stand-in models.
#include <algorithm>
#include <cstring>
#include <string>

#include "check.hpp"
#include "scene.hpp"

namespace {
struct Fixture {
    scene::Scene s;
    scene::Models m;
    scene::Vault v;
    fr_config config;
    fr_reader *reader = nullptr;

    explicit Fixture(bool with_models = true, const char *version = "fr-test-1.0.0") {
        m.scene = &s;
        fr_config_default(&config);
        config.timeout_ms = 3000;
        const fr_models t = scene::table(m, version);
        const fr_vault vt = scene::table(v);
        reader = fr_reader_new(with_models ? &t : nullptr, &vt, &config);
    }
    ~Fixture() { fr_reader_free(reader); }

    scene::Run enrol(const scene::Options &o = {}) { return scene::run(reader, FR_ENROL, s, o); }
    scene::Run verify(const scene::Options &o = {}) { return scene::run(reader, FR_VERIFY, s, o); }
};

bool evidence_is_plain(const fr_result &r) {
    const std::string id(r.check_id);
    return id.size() == 35 && id.rfind("fc_", 0) == 0 && std::string(r.model_version) == "fr-test-1.0.0" &&
           r.match >= 0 && r.match <= 1 && r.liveness >= 0 && r.liveness <= 1 && r.rppg >= 0 && r.rppg <= 1 &&
           r.deepfake >= 0 && r.deepfake <= 1 &&
           std::all_of(r.durations_ms, r.durations_ms + FR_STEPS, [](int64_t d) { return d >= 0; });
}
}  // namespace

TEST(enrol_then_verify_the_same_person_passes) {
    Fixture f;
    CHECK_EQ(fr_has_template(f.reader), 0);
    const scene::Run e = f.enrol();
    CHECK_EQ(e.result.outcome, FR_PASSED);
    CHECK_EQ(f.v.saves, 1);
    CHECK_EQ(fr_has_template(f.reader), 1);
    CHECK(evidence_is_plain(e.result));

    const scene::Run r = f.verify();
    CHECK_EQ(r.result.outcome, FR_PASSED);
    CHECK_EQ(r.result.has_evidence, 1);
    CHECK(r.result.match > 0.95f);
    CHECK(r.result.rppg > 0.6f);
    CHECK(r.result.liveness > 0.9f);
    CHECK_EQ(r.result.camera_integrity, FR_CAMERA_REAL);
    CHECK(evidence_is_plain(r.result));
    CHECK(r.result.durations_ms[FR_STEP_CAPTURE] >= 1200 && r.result.durations_ms[FR_STEP_CAPTURE] < 1500);
    // About 1.2 s of frames at 30 a second, then done.
    CHECK(r.statuses.size() >= 36 && r.statuses.size() <= 40);
    CHECK_EQ(r.statuses.back(), FR_DONE);
}

TEST(someone_else_does_not_match) {
    Fixture f;
    f.enrol();
    f.s.identity = 5;
    const scene::Run r = f.verify();
    CHECK_EQ(r.result.outcome, FR_FAILED);
    CHECK_EQ(r.result.reason, FR_NO_MATCH);
    CHECK_EQ(r.result.has_evidence, 1);
    CHECK(r.result.match < 0.1f);
}

TEST(a_photo_without_a_pulse_is_not_live) {
    Fixture f;
    f.enrol();
    f.s.pulse = 0;
    const scene::Run r = f.verify();
    CHECK_EQ(r.result.outcome, FR_FAILED);
    CHECK_EQ(r.result.reason, FR_NOT_LIVE);
    CHECK(r.result.rppg < 0.3f);
}

TEST(a_screen_whose_background_pulses_with_the_face_is_not_live) {
    Fixture f;
    f.enrol();
    f.s.screen_pulse = f.s.pulse;
    const scene::Run r = f.verify();
    CHECK_EQ(r.result.outcome, FR_FAILED);
    CHECK_EQ(r.result.reason, FR_NOT_LIVE);
    CHECK(r.result.liveness < 0.5f);
}

TEST(the_attack_and_deepfake_models_can_each_refuse) {
    Fixture f;
    f.enrol();
    f.m.pad = 0.4f;
    CHECK_EQ(f.verify().result.reason, FR_NOT_LIVE);
    f.m.pad = 0.97f;
    f.m.deepfake = 0.6f;
    CHECK_EQ(f.verify().result.reason, FR_NOT_LIVE);
}

TEST(a_perfectly_regular_or_repeated_stream_is_treated_as_injected) {
    Fixture f;
    f.enrol();
    scene::Options regular;
    regular.jitter = false;
    scene::Run r = f.verify(regular);
    CHECK_EQ(r.result.reason, FR_NOT_LIVE);
    CHECK_EQ(r.result.camera_integrity, FR_CAMERA_VIRTUAL);
    scene::Options repeated;
    repeated.repeat_frames = true;
    r = f.verify(repeated);
    CHECK_EQ(r.result.reason, FR_NOT_LIVE);
    CHECK_EQ(r.result.camera_integrity, FR_CAMERA_VIRTUAL);
}

TEST(checks_that_cannot_run_are_unavailable_never_a_pass) {
    {
        Fixture f;
        CHECK_EQ(f.verify().result.reason, FR_NO_TEMPLATE);
        scene::Options virt;
        virt.physical = 0;
        const scene::Run r = f.enrol(virt);
        CHECK_EQ(r.result.outcome, FR_UNAVAILABLE);
        CHECK_EQ(r.result.reason, FR_VIRTUAL_CAMERA);
        CHECK(r.statuses.empty());
    }
    {
        Fixture f(false);
        const scene::Run r = f.enrol();
        CHECK_EQ(r.result.outcome, FR_UNAVAILABLE);
        CHECK_EQ(r.result.reason, FR_MODEL_INVALID);
        CHECK_EQ(r.result.has_evidence, 0);
    }
    {
        Fixture f(true, "");  // a package without a version is not a package
        CHECK_EQ(f.enrol().result.reason, FR_MODEL_INVALID);
    }
    {
        Fixture f;
        f.m.embed_fails = true;
        const scene::Run r = f.enrol();
        CHECK_EQ(r.result.outcome, FR_UNAVAILABLE);
        CHECK_EQ(r.result.reason, FR_MODEL_INVALID);
        CHECK_EQ(f.v.saves, 0);
    }
    {
        Fixture f;
        f.v.save_fails = true;
        const scene::Run r = f.enrol();
        CHECK_EQ(r.result.outcome, FR_UNAVAILABLE);
        CHECK_EQ(r.result.reason, FR_NO_TEMPLATE);
        CHECK_EQ(r.result.has_evidence, 0);
    }
}

TEST(a_template_from_older_models_needs_enrolling_again) {
    scene::Vault shared;
    {
        Fixture f;
        f.enrol();
        shared = f.v;
    }
    Fixture g(true, "fr-test-2.0.0");
    g.v = shared;
    CHECK_EQ(fr_has_template(g.reader), 0);
    CHECK_EQ(g.verify().result.reason, FR_NO_TEMPLATE);
}

TEST(poor_light_and_an_off_centre_face_fail_with_their_reason) {
    Fixture f;
    f.enrol();
    scene::Scene lit = f.s;
    f.s.brightness = 0.15;
    scene::Run r = f.verify();
    CHECK_EQ(r.result.outcome, FR_FAILED);
    CHECK_EQ(r.result.reason, FR_POOR_LIGHT);
    CHECK_EQ(r.result.has_evidence, 0);
    CHECK(std::count(r.statuses.begin(), r.statuses.end(), FR_HINT_LIGHT) > 10);
    f.s = lit;
    f.s.cx = 270;
    r = f.verify();
    CHECK_EQ(r.result.reason, FR_FACE_NOT_CENTRED);
    CHECK(std::count(r.statuses.begin(), r.statuses.end(), FR_HINT_CENTRE) > 10);
}

TEST(two_faces_ask_for_one) {
    Fixture f;
    f.enrol();
    f.m.faces = 2;
    const scene::Run r = f.verify();
    CHECK_EQ(r.statuses.front(), FR_HINT_ONE_FACE);
    CHECK_EQ(r.result.reason, FR_FACE_NOT_CENTRED);
}

TEST(step_up_looks_longer) {
    Fixture f;
    f.enrol();
    scene::Options up;
    up.step_up = true;
    const scene::Run r = f.verify(up);
    CHECK_EQ(r.result.outcome, FR_PASSED);
    CHECK(r.statuses.size() >= 54);
}

TEST(cancel_and_delete) {
    Fixture f;
    f.enrol();
    const fr_camera cam{1};
    CHECK_EQ(fr_begin(f.reader, FR_VERIFY, 0, &cam), FR_CONTINUE);
    fr_cancel(f.reader);
    fr_result r;
    CHECK_EQ(fr_finish(f.reader, &r), 0);
    CHECK_EQ(r.outcome, FR_CANCELLED);
    CHECK_EQ(fr_finish(f.reader, &r), -1);  // nothing left to finish

    CHECK_EQ(fr_delete_template(f.reader), 0);
    CHECK_EQ(f.v.erases, 1);
    CHECK_EQ(fr_has_template(f.reader), 0);
}

TEST(the_c_interface_refuses_missing_pieces) {
    scene::Models m;
    const fr_models t = scene::table(m);
    CHECK(fr_reader_new(&t, nullptr, nullptr) == nullptr);
    fr_vault half{nullptr, nullptr, nullptr, nullptr};
    CHECK(fr_reader_new(&t, &half, nullptr) == nullptr);
    CHECK_EQ(fr_begin(nullptr, FR_VERIFY, 0, nullptr), -1);
    CHECK_EQ(fr_push_frame(nullptr, nullptr), FR_DONE);
    CHECK_EQ(fr_abi_version(), FR_ABI_VERSION);
}
