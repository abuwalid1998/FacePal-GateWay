#include <cmath>
#include <random>
#include <vector>

#include "check.hpp"
#include "core.hpp"
#include "scene.hpp"

TEST(nv21_and_bgra_read_the_same_colour_as_rgba) {
    // 16 x 16 grey frame in NV21: Y = 128, U = V = 128 gives grey 128.
    std::vector<uint8_t> nv21(16 * 16 * 3 / 2, 128);
    fr_frame f{nv21.data(), 16, 16, 16, FR_PIXEL_NV21, 0};
    CHECK(fr::frame_ok(f));
    const fr::Rgb g = fr::pixel(f, 3, 5);
    CHECK_NEAR(g.r, 128, 0.01);
    CHECK_NEAR(g.g, 128, 0.01);
    CHECK_NEAR(g.b, 128, 0.01);
    // V > 128 pushes red up and green down.
    nv21[16 * 16] = 200;  // V of the top-left 2 x 2 block
    const fr::Rgb red = fr::pixel(f, 0, 0);
    CHECK(red.r > 200 && red.g < 100);

    std::vector<uint8_t> bgra(16 * 16 * 4, 0);
    bgra[0] = 10, bgra[1] = 20, bgra[2] = 30;
    fr_frame b{bgra.data(), 16, 16, 64, FR_PIXEL_BGRA8, 0};
    const fr::Rgb c = fr::pixel(b, 0, 0);
    CHECK_EQ(c.r, 30.0);
    CHECK_EQ(c.b, 10.0);
}

TEST(frames_with_impossible_geometry_are_refused) {
    std::vector<uint8_t> px(64 * 64 * 4);
    CHECK(!fr::frame_ok({nullptr, 64, 64, 256, FR_PIXEL_RGBA8, 0}));
    CHECK(!fr::frame_ok({px.data(), 64, 64, 100, FR_PIXEL_RGBA8, 0}));   // stride shorter than a row
    CHECK(!fr::frame_ok({px.data(), 63, 64, 64, FR_PIXEL_NV21, 0}));     // odd width in NV21
    CHECK(!fr::frame_ok({px.data(), 64, 64, 256, 9, 0}));
    CHECK(fr::frame_ok({px.data(), 64, 64, 256, FR_PIXEL_RGBA8, 0}));
}

TEST(similarity_recovers_a_known_rotation_scale_and_shift) {
    const double angle = 10 * 3.14159265358979 / 180, scale = 1.5;
    fr::Similarity truth;
    truth.a = scale * std::cos(angle);
    truth.b = scale * std::sin(angle);
    truth.tx = 12;
    truth.ty = -7;
    fr_point src[5], dst[5];
    for (int i = 0; i < 5; ++i) {
        src[i] = {fr::kReference[i].x * 2.1f + 30, fr::kReference[i].y * 1.9f + 11};
        dst[i] = truth.apply(src[i]);
    }
    const fr::Similarity s = fr::estimate_similarity(src, dst, 5);
    CHECK_NEAR(s.a, truth.a, 1e-5);
    CHECK_NEAR(s.b, truth.b, 1e-5);
    CHECK_NEAR(s.tx, truth.tx, 1e-3);
    CHECK_NEAR(s.ty, truth.ty, 1e-3);
    const fr_point back = s.invert(s.apply({5, 9}));
    CHECK_NEAR(back.x, 5, 1e-4);
    CHECK_NEAR(back.y, 9, 1e-4);
}

TEST(alignment_puts_the_eyes_where_the_models_expect_them) {
    scene::Scene s;
    s.noise = 0;
    std::mt19937 rng(1);
    std::vector<uint8_t> buf;
    const fr_frame f = scene::render(s, 0, rng, buf);
    std::vector<uint8_t> out(fr::kAlignedBytes);
    fr::align(f, scene::face_of(s), out.data());
    // The drawn eyes are dark; the reference eye points must land on them.
    for (int e = 0; e < 2; ++e) {
        const int x = static_cast<int>(std::lround(fr::kReference[e].x));
        const int y = static_cast<int>(std::lround(fr::kReference[e].y));
        CHECK(out[(y * FR_ALIGNED_SIZE + x) * 3] < 60);
    }
    CHECK(fr::sharpness(out.data()) > fr::kMinSharpness);
}

TEST(quality_asks_for_a_centred_close_lit_face) {
    scene::Scene s;
    std::mt19937 rng(1);
    std::vector<uint8_t> buf;
    fr_frame f = scene::render(s, 0, rng, buf);
    CHECK(fr::check_geometry(f, scene::face_of(s)) == fr::Quality::Ok);
    CHECK(fr::check_light(f, scene::face_of(s)) == fr::Quality::Ok);

    scene::Scene small = s;
    small.rx = 20, small.ry = 26;
    CHECK(fr::check_geometry(f, scene::face_of(small)) == fr::Quality::Closer);
    scene::Scene aside = s;
    aside.cx = 270;
    CHECK(fr::check_geometry(f, scene::face_of(aside)) == fr::Quality::Centre);

    fr_face tilted = scene::face_of(s);
    tilted.landmarks[1].y += 30;  // 30 degrees of roll
    CHECK(fr::check_geometry(f, tilted) == fr::Quality::Centre);

    scene::Scene dark = s;
    dark.brightness = 0.15;
    f = scene::render(dark, 0, rng, buf);
    CHECK(fr::check_light(f, scene::face_of(dark)) == fr::Quality::Light);
}
