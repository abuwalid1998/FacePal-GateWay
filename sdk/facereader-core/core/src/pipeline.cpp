// The check itself and the C entry points: frames in, an evidence record out.
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <new>
#include <random>

#include "core.hpp"

namespace fr {

namespace {
constexpr int kMaxFaces = 4;
constexpr int kMinUsableFrames = 10;
constexpr size_t kMaxCrops = 96;
constexpr int kPadCrops = 3, kVerifyCrops = 3, kEnrolCrops = 5, kDeepfakeCrops = 8;
constexpr float kMinDetection = 0.5f;
constexpr size_t kTemplateCapacity = 7 + 255 + 4 * FR_MAX_EMBEDDING;

using Clock = std::chrono::steady_clock;
double ms_since(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

std::string check_id() {
    std::random_device rd;
    char out[40];
    std::snprintf(out, sizeof out, "fc_%08x%08x%08x%08x", rd(), rd(), rd(), rd());
    return out;
}

void copy40(char *dst, const std::string &src) {
    const size_t n = std::min<size_t>(src.size(), 40);
    std::memcpy(dst, src.data(), n);
    dst[n] = '\0';
}
}  // namespace

bool models_ok(const fr_models *m) {
    if (!m || !m->version || !m->detect || !m->embed || !m->pad || !m->deepfake) return false;
    const size_t len = std::strlen(m->version);
    if (len < 1 || len > 40) return false;
    for (size_t i = 0; i < len; ++i)
        if (m->version[i] < 0x21 || m->version[i] > 0x7e) return false;
    return m->embedding_size >= FR_MIN_EMBEDDING && m->embedding_size <= FR_MAX_EMBEDDING &&
           std::isfinite(m->match_scale) && m->match_scale > 0 && std::isfinite(m->match_offset) &&
           m->match_offset > -1 && m->match_offset < 1;
}

Thresholds effective(const fr_config &c, bool step_up) {
    auto finite_or = [](float v, float fallback) { return std::isfinite(v) ? v : fallback; };
    Thresholds t{std::clamp(finite_or(c.min_match, 1.0f), kFloors.min_match, 1.0f),
                 std::clamp(finite_or(c.min_liveness, 1.0f), kFloors.min_liveness, 1.0f),
                 std::clamp(finite_or(c.min_rppg, 1.0f), kFloors.min_rppg, 1.0f),
                 std::clamp(finite_or(c.max_deepfake, 0.0f), 0.0f, kFloors.max_deepfake)};
    if (step_up) {
        t.min_liveness = std::min(0.99f, t.min_liveness + 0.05f);
        t.min_rppg = std::min(0.95f, t.min_rppg + 0.10f);
        t.max_deepfake *= 0.5f;
    }
    return t;
}

struct Crop {
    std::array<uint8_t, kAlignedBytes> pixels;
    double sharpness;
};

class Reader {
public:
    Reader(const fr_models *models, const fr_vault &vault, const fr_config &config)
        : vault_(vault), config_(config), models_ok_(models_ok(models)) {
        if (models) models_ = *models;
        config_.capture_ms = std::clamp(config_.capture_ms, 600, 5000);
        config_.timeout_ms = std::clamp(config_.timeout_ms, config_.capture_ms + 1000, 30000);
    }
    ~Reader() { reset(); }

    bool has_template() {
        std::vector<float> t;
        const bool ok = load_template(&t);
        wipe(t);
        return ok;
    }

    int32_t delete_template() { return vault_.erase(vault_.ctx) == 0 ? 0 : -1; }

    int32_t begin(fr_mode mode, int32_t step_up, const fr_camera *camera) {
        reset();
        active_ = true;
        mode_ = mode;
        step_up_ = step_up != 0;
        physical_ = camera ? camera->physical : -1;
        capture_ms_ = step_up_ ? config_.capture_ms * 3 / 2 : config_.capture_ms;
        if (!camera) return preset(FR_NO_CAMERA);
        if (physical_ == 0) return preset(FR_VIRTUAL_CAMERA);
        if (!models_ok_) return preset(FR_MODEL_INVALID);
        if (mode == FR_VERIFY && !load_template(&template_)) return preset(FR_NO_TEMPLATE);
        return FR_CONTINUE;
    }

    int32_t push(const fr_frame *frame) {
        if (!active_ || done_) return FR_DONE;
        if (!frame || !frame_ok(*frame)) return FR_CONTINUE;
        const fr_frame &f = *frame;
        timing_.add(f.timestamp_ns, frame_hash(f));
        if (first_ns_ < 0) first_ns_ = f.timestamp_ns;
        last_ns_ = std::max(last_ns_, f.timestamp_ns);
        const int32_t status = look(f);
        if ((last_ns_ - first_ns_) / 1000000 >= config_.timeout_ms) done_ = true;
        if (usable_ >= kMinUsableFrames && (last_usable_ns_ - first_usable_ns_) / 1000000 >= capture_ms_)
            done_ = true;
        if (status != FR_CONTINUE) ++hints_[status];
        return done_ ? FR_DONE : status;
    }

    void cancel() {
        if (active_) cancelled_ = done_ = true;
    }

    int32_t finish(fr_result *r) {
        if (!active_ || !r) return -1;
        std::memset(r, 0, sizeof *r);
        copy40(r->check_id, check_id());
        if (models_ok_) copy40(r->model_version, models_.version);
        r->camera_integrity = FR_CAMERA_UNKNOWN;
        if (cancelled_) {
            r->outcome = FR_CANCELLED;
        } else if (preset_ != FR_REASON_NONE) {
            r->outcome = FR_UNAVAILABLE;
            r->reason = preset_;
        } else if (!enough()) {
            r->outcome = FR_FAILED;
            r->reason = why_not_enough();
        } else {
            decide(r);
        }
        reset();
        return 0;
    }

private:
    int32_t preset(fr_reason reason) {
        preset_ = reason;
        done_ = true;
        return FR_DONE;
    }

    bool enough() const {
        return usable_ >= kMinUsableFrames && (last_usable_ns_ - first_usable_ns_) / 1000000 >= capture_ms_;
    }

    fr_reason why_not_enough() const {
        const int light = hints_[FR_HINT_LIGHT];
        const int place = hints_[FR_HINT_CENTRE] + hints_[FR_HINT_CLOSER] + hints_[FR_HINT_ONE_FACE];
        if (light > 0 && light >= place) return FR_POOR_LIGHT;
        if (place > 0) return FR_FACE_NOT_CENTRED;
        return FR_TIMED_OUT;
    }

    int32_t look(const fr_frame &f) {
        const auto t0 = Clock::now();
        std::array<fr_face, kMaxFaces> faces{};
        const int32_t found = models_.detect(models_.ctx, &f, faces.data(), kMaxFaces);
        int32_t status = FR_CONTINUE;
        fr_face face{};
        int confident = 0;
        for (int i = 0; i < std::min<int32_t>(std::max(found, 0), kMaxFaces); ++i) {
            if (faces[i].confidence >= kMinDetection) {
                face = faces[i];
                ++confident;
            }
        }
        if (found > kMaxFaces) confident = found;
        if (confident == 0) status = FR_HINT_CENTRE;
        else if (confident > 1) status = FR_HINT_ONE_FACE;
        else if (Quality q = check_geometry(f, face); q != Quality::Ok) status = q == Quality::Closer ? FR_HINT_CLOSER : FR_HINT_CENTRE;
        else if (check_light(f, face) != Quality::Ok) status = FR_HINT_LIGHT;
        if (status == FR_CONTINUE) {
            auto crop = std::make_unique<Crop>();
            align(f, face, crop->pixels.data());
            crop->sharpness = sharpness(crop->pixels.data());
            bool skin_ok = false, bg_ok = false;
            const Rgb skin = skin_mean(f, face, &skin_ok);
            const Rgb bg = background_mean(f, face, &bg_ok);
            if (crop->sharpness < kMinSharpness) {
                status = FR_HINT_HOLD_STILL;
                wipe(crop->pixels.data(), crop->pixels.size());
            } else if (!skin_ok) {
                status = FR_HINT_LIGHT;
                wipe(crop->pixels.data(), crop->pixels.size());
            } else {
                const double t = (f.timestamp_ns - first_ns_) / 1e9;
                face_trace_.add(t, skin);
                bg_ok_ = bg_ok_ && bg_ok;
                bg_trace_.add(t, bg);
                if (crops_.size() < kMaxCrops) crops_.push_back(std::move(crop));
                else wipe(crop->pixels.data(), crop->pixels.size());
                if (first_usable_ns_ < 0) first_usable_ns_ = f.timestamp_ns;
                last_usable_ns_ = f.timestamp_ns;
                ++usable_;
            }
        }
        geometry_ms_ += ms_since(t0);
        return status;
    }

    // Indices of the n sharpest crops, and of n crops spread evenly over time.
    std::vector<size_t> sharpest(size_t n) const {
        std::vector<size_t> idx(crops_.size());
        for (size_t i = 0; i < idx.size(); ++i) idx[i] = i;
        std::stable_sort(idx.begin(), idx.end(), [&](size_t a, size_t b) { return crops_[a]->sharpness > crops_[b]->sharpness; });
        idx.resize(std::min(n, idx.size()));
        return idx;
    }
    std::vector<size_t> spread(size_t n) const {
        std::vector<size_t> idx;
        const size_t k = std::min(n, crops_.size());
        for (size_t i = 0; i < k; ++i) idx.push_back(k == 1 ? 0 : i * (crops_.size() - 1) / (k - 1));
        return idx;
    }

    bool embed(size_t i, std::vector<float> *out) {
        out->assign(models_.embedding_size, 0.0f);
        if (models_.embed(models_.ctx, crops_[i]->pixels.data(), out->data()) != 0) return false;
        for (float v : *out)
            if (!std::isfinite(v)) return false;
        normalise(*out);
        return true;
    }

    void decide(fr_result *r) {
        const Thresholds th = effective(config_, step_up_);
        bool model_error = false;

        auto t0 = Clock::now();
        const float rppg = pulse_score(face_trace_);
        const float replay = bg_ok_ ? replay_score(face_trace_, bg_trace_) : 0.0f;
        const double rppg_ms = ms_since(t0);

        t0 = Clock::now();
        float pad_sum = 0;
        const auto pad_idx = sharpest(kPadCrops);
        for (size_t i : pad_idx) {
            float live = 0;
            if (models_.pad(models_.ctx, crops_[i]->pixels.data(), &live) != 0 || !std::isfinite(live)) model_error = true;
            pad_sum += std::clamp(live, 0.0f, 1.0f);
        }
        const float pad = pad_idx.empty() ? 0.0f : pad_sum / pad_idx.size();
        std::vector<const uint8_t *> seq;
        for (size_t i : spread(kDeepfakeCrops)) seq.push_back(crops_[i]->pixels.data());
        float fake = 1;
        if (models_.deepfake(models_.ctx, seq.data(), static_cast<int32_t>(seq.size()), &fake) != 0 || !std::isfinite(fake))
            model_error = true;
        fake = std::clamp(fake, 0.0f, 1.0f);
        const double deepfake_ms = ms_since(t0);

        t0 = Clock::now();
        std::vector<std::vector<float>> embeddings;
        for (size_t i : sharpest(mode_ == FR_ENROL ? kEnrolCrops : kVerifyCrops)) {
            std::vector<float> e;
            if (!embed(i, &e)) model_error = true;
            embeddings.push_back(std::move(e));
        }
        std::vector<float> probe(models_.embedding_size, 0.0f);
        for (const auto &e : embeddings)
            for (size_t k = 0; k < probe.size(); ++k) probe[k] += e[k];
        normalise(probe);
        float cos = 0;
        if (mode_ == FR_VERIFY) {
            cos = cosine(probe, template_);
        } else {
            cos = 1;  // enrolment: the least consistent frame against the mean
            for (const auto &e : embeddings) cos = std::min(cos, cosine(e, probe));
        }
        const float match = calibrate(cos, models_.match_scale, models_.match_offset);
        for (auto &e : embeddings) wipe(e);
        const double match_ms = ms_since(t0);

        if (model_error) {
            wipe(probe);
            r->outcome = FR_UNAVAILABLE;
            r->reason = FR_MODEL_INVALID;
            return;
        }

        const bool injected = timing_.suspicious();
        r->camera_integrity = injected ? FR_CAMERA_VIRTUAL : (physical_ == 1 ? FR_CAMERA_REAL : FR_CAMERA_UNKNOWN);
        r->has_evidence = 1;
        r->match = match;
        r->liveness = liveness_score(pad, replay);
        r->rppg = rppg;
        r->deepfake = fake;
        r->durations_ms[FR_STEP_CAPTURE] = (last_ns_ - first_ns_) / 1000000;
        r->durations_ms[FR_STEP_GEOMETRY] = std::llround(geometry_ms_);
        r->durations_ms[FR_STEP_RPPG] = std::llround(rppg_ms);
        r->durations_ms[FR_STEP_DEEPFAKE] = std::llround(deepfake_ms);
        r->durations_ms[FR_STEP_MATCH] = std::llround(match_ms);

        if (injected || r->liveness < th.min_liveness || r->rppg < th.min_rppg || r->deepfake > th.max_deepfake) {
            r->outcome = FR_FAILED;
            r->reason = FR_NOT_LIVE;
        } else if (r->match < th.min_match) {
            r->outcome = FR_FAILED;
            r->reason = FR_NO_MATCH;
        } else {
            r->outcome = FR_PASSED;
            if (mode_ == FR_ENROL) {
                std::vector<uint8_t> blob = encode_template(models_.version, probe);
                const bool saved = vault_.save(vault_.ctx, blob.data(), blob.size()) == 0;
                wipe(blob);
                if (!saved) {
                    std::memset(r, 0, sizeof *r);
                    r->outcome = FR_UNAVAILABLE;
                    r->reason = FR_NO_TEMPLATE;  // the template could not be kept
                }
            }
        }
        wipe(probe);
    }

    bool load_template(std::vector<float> *out) {
        out->clear();
        if (!models_ok_) return false;
        std::vector<uint8_t> buf(kTemplateCapacity);
        size_t len = 0;
        const bool ok = vault_.load(vault_.ctx, buf.data(), buf.size(), &len) == 0 && len <= buf.size() &&
                        decode_template(buf.data(), len, models_.version, models_.embedding_size, out);
        wipe(buf);
        return ok;
    }

    void reset() {
        for (auto &c : crops_) wipe(c->pixels.data(), c->pixels.size());
        crops_.clear();
        wipe(template_);
        face_trace_.clear();
        bg_trace_.clear();
        timing_.clear();
        active_ = done_ = cancelled_ = false;
        bg_ok_ = true;
        preset_ = FR_REASON_NONE;
        first_ns_ = last_ns_ = first_usable_ns_ = last_usable_ns_ = -1;
        usable_ = 0;
        geometry_ms_ = 0;
        hints_.fill(0);
    }

    fr_models models_{};
    fr_vault vault_;
    fr_config config_;
    bool models_ok_;

    bool active_ = false, done_ = false, cancelled_ = false, step_up_ = false, bg_ok_ = true;
    fr_mode mode_ = FR_VERIFY;
    int32_t physical_ = -1;
    int32_t capture_ms_ = 0;
    fr_reason preset_ = FR_REASON_NONE;
    int64_t first_ns_ = -1, last_ns_ = -1, first_usable_ns_ = -1, last_usable_ns_ = -1;
    int usable_ = 0;
    double geometry_ms_ = 0;
    std::array<int, 7> hints_{};
    TimingCheck timing_;
    ColourTrace face_trace_, bg_trace_;
    std::vector<std::unique_ptr<Crop>> crops_;
    std::vector<float> template_;
};

}  // namespace fr

struct fr_reader {
    fr::Reader impl;
};

extern "C" {

int32_t fr_abi_version(void) { return FR_ABI_VERSION; }

void fr_config_default(fr_config *c) {
    if (!c) return;
    c->capture_ms = 1200;
    c->timeout_ms = 8000;
    c->min_match = 0.90f;
    c->min_liveness = 0.90f;
    c->min_rppg = 0.60f;
    c->max_deepfake = 0.10f;
}

fr_reader *fr_reader_new(const fr_models *models, const fr_vault *vault, const fr_config *config) {
    if (!vault || !vault->save || !vault->load || !vault->erase) return nullptr;
    fr_config c;
    fr_config_default(&c);
    if (config) c = *config;
    return new (std::nothrow) fr_reader{fr::Reader(models, *vault, c)};
}

void fr_reader_free(fr_reader *r) { delete r; }

int32_t fr_has_template(fr_reader *r) { return r && r->impl.has_template() ? 1 : 0; }

int32_t fr_delete_template(fr_reader *r) { return r ? r->impl.delete_template() : -1; }

int32_t fr_begin(fr_reader *r, int32_t mode, int32_t step_up, const fr_camera *camera) {
    if (!r || (mode != FR_ENROL && mode != FR_VERIFY)) return -1;
    return r->impl.begin(static_cast<fr_mode>(mode), step_up, camera);
}

int32_t fr_push_frame(fr_reader *r, const fr_frame *frame) { return r ? r->impl.push(frame) : FR_DONE; }

void fr_cancel(fr_reader *r) {
    if (r) r->impl.cancel();
}

int32_t fr_finish(fr_reader *r, fr_result *result) { return r ? r->impl.finish(result) : -1; }

}  // extern "C"
