// Synthetic camera scenes and stand-in models for the core tests. No real face, no real model:
// the scene draws a skin-coloured oval with eyes, a mouth, a pulse and sensor noise, and the
// stand-in detector reports where it drew them.
#pragma once

#include <cstdint>
#include <random>
#include <vector>

#include "core.hpp"

namespace scene {

struct Scene {
    int width = 320, height = 240;
    double cx = 160, cy = 120, rx = 55, ry = 70;
    fr::Rgb skin{190, 140, 120};
    fr::Rgb background{90, 110, 140};
    int identity = 3;           // drawn as a flat patch the stand-in embedder reads
    double pulse_hz = 1.2;      // 72 beats a minute
    double pulse = 0.006;       // relative colour change along the blood-volume direction
    double screen_pulse = 0.0;  // the same change on the background too (a replayed screen)
    double noise = 2.0;         // sensor noise, levels (standard deviation)
    double brightness = 1.0;
};

// Pixels in RGBA order; the caller keeps the buffer alive while the frame is in use.
fr_frame render(const Scene &s, double seconds, std::mt19937 &rng, std::vector<uint8_t> &rgba);
fr_face face_of(const Scene &s);

struct Models {
    const Scene *scene = nullptr;
    int faces = 1;
    float pad = 0.97f;
    float deepfake = 0.03f;
    bool embed_fails = false;
    int detect_calls = 0;
};
fr_models table(Models &m, const char *version = "fr-test-1.0.0");

struct Vault {
    std::vector<uint8_t> sealed;  // a real vault seals; the stand-in keeps the bytes
    bool stored = false;
    bool save_fails = false;
    int saves = 0, erases = 0;
};
fr_vault table(Vault &v);

struct Run {
    fr_result result{};
    std::vector<int> statuses;
};

struct Options {
    int max_frames = 400;
    double fps = 30;
    bool jitter = true;
    bool step_up = false;
    int32_t physical = 1;
    bool repeat_frames = false;  // every frame sent twice: a looped or injected stream
};

Run run(fr_reader *reader, fr_mode mode, const Scene &s, const Options &o = {});

}  // namespace scene
