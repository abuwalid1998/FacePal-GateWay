#include "scene.hpp"

#include <algorithm>
#include <cmath>

namespace scene {

namespace {
constexpr double kPi = 3.14159265358979323846;
// Blood-volume pulse colour direction (normalised), after de Haan and van Leest.
constexpr double kPbv[3] = {0.333, 0.777, 0.535};

double k_of(const Scene &s) { return s.rx / 40.0; }

fr_point to_frame(const Scene &s, double u, double v) {
    const double k = k_of(s);
    return {static_cast<float>(s.cx + (u - 56) * k), static_cast<float>(s.cy + (v - 66) * k)};
}

uint8_t clamp8(double v) { return static_cast<uint8_t>(std::clamp(std::lround(v), 0L, 255L)); }
}  // namespace

fr_face face_of(const Scene &s) {
    fr_face f{};
    f.left = static_cast<float>(s.cx - s.rx);
    f.right = static_cast<float>(s.cx + s.rx);
    f.top = static_cast<float>(s.cy - s.ry);
    f.bottom = static_cast<float>(s.cy + s.ry);
    f.confidence = 0.99f;
    for (int i = 0; i < 5; ++i) f.landmarks[i] = to_frame(s, fr::kReference[i].x, fr::kReference[i].y);
    return f;
}

fr_frame render(const Scene &s, double t, std::mt19937 &rng, std::vector<uint8_t> &rgba) {
    rgba.assign(static_cast<size_t>(s.width) * s.height * 4, 255);
    // Sensor noise from a fixed table of unit normals, read from a random start each frame.
    static const std::vector<double> table = [] {
        std::mt19937 g(7);
        std::normal_distribution<double> n(0.0, 1.0);
        std::vector<double> v(1 << 16);
        for (double &x : v) x = n(g);
        return v;
    }();
    size_t at = rng() & 0xffff;
    auto noise = [&](std::mt19937 &) { at = (at + 7919) & 0xffff; return table[at] * s.noise; };
    const fr_face face = face_of(s);
    const double eye_r = 0.12 * std::hypot(face.landmarks[1].x - face.landmarks[0].x, face.landmarks[1].y - face.landmarks[0].y);
    const fr_point p0 = to_frame(s, 48, 76), p1 = to_frame(s, 64, 86);
    const double wave = std::sin(2 * kPi * s.pulse_hz * t);
    for (int y = 0; y < s.height; ++y) {
        for (int x = 0; x < s.width; ++x) {
            double c[3];
            const double ex = (x - s.cx) / s.rx, ey = (y - s.cy) / s.ry;
            bool flat = false;
            if (ex * ex + ey * ey <= 1) {
                const double tex = static_cast<double>(((unsigned(x) * 73856093u) ^ (unsigned(y) * 19349663u)) % 25u) - 12;
                const double base[3] = {s.skin.r, s.skin.g, s.skin.b};
                for (int i = 0; i < 3; ++i) c[i] = base[i] * (1 + s.pulse * kPbv[i] * wave) + tex;
                for (int e = 0; e < 2; ++e)
                    if (std::hypot(x - face.landmarks[e].x, y - face.landmarks[e].y) < eye_r) c[0] = 40, c[1] = c[2] = 30;
                const fr_point &ml = face.landmarks[3], &mr = face.landmarks[4];
                if (x >= ml.x && x <= mr.x && std::fabs(y - (ml.y + mr.y) / 2) < 1.6) c[0] = 120, c[1] = 50, c[2] = 60;
                if (x >= p0.x && x <= p1.x && y >= p0.y && y <= p1.y) {
                    c[0] = 16 + 32.0 * s.identity, c[1] = 200, c[2] = 50;
                    flat = true;
                }
            } else {
                const double base[3] = {s.background.r, s.background.g, s.background.b};
                for (int i = 0; i < 3; ++i) c[i] = base[i] * (1 + s.screen_pulse * kPbv[i] * wave);
            }
            uint8_t *p = &rgba[(static_cast<size_t>(y) * s.width + x) * 4];
            for (int i = 0; i < 3; ++i) p[i] = clamp8(flat ? c[i] : c[i] * s.brightness + noise(rng));
        }
    }
    fr_frame f{};
    f.data = rgba.data();
    f.width = s.width;
    f.height = s.height;
    f.stride = s.width * 4;
    f.format = FR_PIXEL_RGBA8;
    return f;
}

namespace {
int32_t detect(void *ctx, const fr_frame *, fr_face *faces, int32_t capacity) {
    auto *m = static_cast<Models *>(ctx);
    ++m->detect_calls;
    for (int i = 0; i < std::min(m->faces, capacity); ++i) {
        faces[i] = face_of(*m->scene);
        for (auto &p : faces[i].landmarks) p.x += 30.0f * i;
    }
    return m->faces;
}

int32_t embed(void *ctx, const uint8_t *aligned, float *out) {
    auto *m = static_cast<Models *>(ctx);
    if (m->embed_fails) return -1;
    double r = 0;
    int n = 0;
    for (int y = 78; y <= 84; ++y)
        for (int x = 50; x <= 62; ++x, ++n) r += aligned[(y * FR_ALIGNED_SIZE + x) * 3];
    const long id = std::lround((r / n - 16) / 32);
    uint32_t state = static_cast<uint32_t>(id) * 2654435761u + 12345u;
    for (int i = 0; i < 128; ++i) {
        state = state * 1664525u + 1013904223u;
        out[i] = static_cast<float>(state >> 8) / static_cast<float>(1u << 24) * 2.0f - 1.0f;
    }
    return 0;
}

int32_t pad(void *ctx, const uint8_t *, float *live) {
    *live = static_cast<Models *>(ctx)->pad;
    return 0;
}

int32_t deepfake(void *ctx, const uint8_t *const *, int32_t count, float *fake) {
    *fake = count > 0 ? static_cast<Models *>(ctx)->deepfake : 1.0f;
    return 0;
}

int32_t save(void *ctx, const uint8_t *plain, size_t length) {
    auto *v = static_cast<Vault *>(ctx);
    if (v->save_fails) return -1;
    v->sealed.assign(plain, plain + length);
    v->stored = true;
    ++v->saves;
    return 0;
}

int32_t load(void *ctx, uint8_t *plain, size_t capacity, size_t *length) {
    auto *v = static_cast<Vault *>(ctx);
    if (!v->stored) return 1;
    if (v->sealed.size() > capacity) return -1;
    std::copy(v->sealed.begin(), v->sealed.end(), plain);
    *length = v->sealed.size();
    return 0;
}

int32_t erase(void *ctx) {
    auto *v = static_cast<Vault *>(ctx);
    v->sealed.clear();
    v->stored = false;
    ++v->erases;
    return 0;
}
}  // namespace

fr_models table(Models &m, const char *version) {
    fr_models t{};
    t.ctx = &m;
    t.version = version;
    t.embedding_size = 128;
    t.match_scale = 14.0f;
    t.match_offset = 0.55f;
    t.detect = detect;
    t.embed = embed;
    t.pad = pad;
    t.deepfake = deepfake;
    return t;
}

fr_vault table(Vault &v) { return {&v, save, load, erase}; }

Run run(fr_reader *reader, fr_mode mode, const Scene &s, const Options &o) {
    Run out;
    std::mt19937 rng(42);
    std::uniform_real_distribution<double> jitter(-0.0004, 0.0004);
    const fr_camera cam{o.physical};
    int32_t st = fr_begin(reader, mode, o.step_up ? 1 : 0, &cam);
    std::vector<uint8_t> buf;
    for (int k = 0; st != FR_DONE && k < o.max_frames; ++k) {
        const double t = k / o.fps + (o.jitter ? jitter(rng) : 0.0);
        fr_frame f = render(s, t, rng, buf);
        f.timestamp_ns = 1000000000LL + static_cast<int64_t>(std::llround(t * 1e9));
        st = fr_push_frame(reader, &f);
        out.statuses.push_back(st);
        if (o.repeat_frames && st != FR_DONE) {
            f.timestamp_ns += static_cast<int64_t>(5e8 / o.fps);
            st = fr_push_frame(reader, &f);
            out.statuses.push_back(st);
        }
    }
    fr_finish(reader, &out.result);
    return out;
}

}  // namespace scene
