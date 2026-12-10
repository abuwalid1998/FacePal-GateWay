// FaceReader core internals (stage R, ADR-0022). Red zone: ML lead and security lead.
// Nothing here is part of the C interface; tests include it to check each step on its own.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "facereader/facereader.h"

namespace fr {

struct Rgb {
    double r = 0, g = 0, b = 0;
};

// ---- image.cpp: pixel access for the three frame formats ----
bool frame_ok(const fr_frame &f);
Rgb pixel(const fr_frame &f, int x, int y);         // clamped to the frame
Rgb sample(const fr_frame &f, double x, double y);  // bilinear; black outside the frame
double luma(const Rgb &c);
uint64_t frame_hash(const fr_frame &f);             // cheap fingerprint for duplicate frames

// ---- align.cpp: five-point similarity alignment to the 112 x 112 reference ----
struct Similarity {
    double a = 1, b = 0, tx = 0, ty = 0;  // x' = a x - b y + tx ; y' = b x + a y + ty
    fr_point apply(fr_point p) const;
    fr_point invert(fr_point p) const;
};
extern const fr_point kReference[5];
Similarity estimate_similarity(const fr_point *src, const fr_point *dst, int n);
constexpr size_t kAlignedBytes = FR_ALIGNED_SIZE * FR_ALIGNED_SIZE * 3;
void align(const fr_frame &f, const fr_face &face, uint8_t *out);

// ---- quality.cpp ----
enum class Quality { Ok, Closer, Centre, Light, HoldStill };
Quality check_geometry(const fr_frame &f, const fr_face &face);
Quality check_light(const fr_frame &f, const fr_face &face);
double sharpness(const uint8_t *aligned);  // variance of the Laplacian of the aligned face
constexpr double kMinSharpness = 15.0;

// ---- rppg.cpp: pulse from the colour of the skin ----
struct ColourTrace {
    std::vector<double> t;  // seconds
    std::vector<Rgb> rgb;
    void add(double seconds, const Rgb &c) {
        t.push_back(seconds);
        rgb.push_back(c);
    }
    size_t size() const { return t.size(); }
    void clear();
};
Rgb skin_mean(const fr_frame &f, const fr_face &face, bool *ok);
Rgb background_mean(const fr_frame &f, const fr_face &face, bool *ok);
std::vector<double> pos_signal(const ColourTrace &trace);  // plane-orthogonal-to-skin, detrended
double periodicity(const std::vector<double> &t, const std::vector<double> &s, double fmin, double fmax);
float pulse_score(const ColourTrace &face);
constexpr double kPulseMinHz = 0.7;  // 42 beats a minute
constexpr double kPulseMaxHz = 3.0;  // 180 beats a minute

// ---- liveness.cpp: replay and injection checks ----
float replay_score(const ColourTrace &face, const ColourTrace &background);
class TimingCheck {
public:
    void add(int64_t timestamp_ns, uint64_t hash);
    bool suspicious() const;
    void clear();

private:
    int64_t last_ns_ = INT64_MIN;
    uint64_t last_hash_ = 0;
    bool backwards_ = false;
    int frames_ = 0;
    int duplicates_ = 0;
    std::vector<double> intervals_;
};
inline float liveness_score(float pad, float replay) { return pad * (1.0f - replay); }

// ---- matcher.cpp: embeddings, matching and the template blob ----
void normalise(std::vector<float> &v);
float cosine(const std::vector<float> &a, const std::vector<float> &b);
float calibrate(float cosine, float scale, float offset);
std::vector<uint8_t> encode_template(const std::string &model_version, const std::vector<float> &embedding);
bool decode_template(const uint8_t *data, size_t length, const std::string &model_version, int dim,
                     std::vector<float> *out);
void wipe(void *p, size_t n);
template <typename T>
void wipe(std::vector<T> &v) {
    if (!v.empty()) wipe(v.data(), v.size() * sizeof(T));
    v.clear();
}

// ---- pipeline.cpp: thresholds ----
struct Thresholds {
    float min_match, min_liveness, min_rppg, max_deepfake;
};
constexpr Thresholds kFloors{0.80f, 0.80f, 0.30f, 0.30f};  // a configuration can only be stricter
Thresholds effective(const fr_config &config, bool step_up);
bool models_ok(const fr_models *m);

}  // namespace fr
