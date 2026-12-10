// Embeddings, the match score and the template blob. The blob is handed to the platform vault,
// which seals it with a hardware key; the core never stores it.
#include <algorithm>
#include <cmath>
#include <cstring>

#include "core.hpp"

namespace fr {

void normalise(std::vector<float> &v) {
    double s = 0;
    for (float x : v) s += double(x) * x;
    const double n = std::sqrt(s);
    if (n <= 1e-12) return;
    for (float &x : v) x = static_cast<float>(x / n);
}

float cosine(const std::vector<float> &a, const std::vector<float> &b) {
    if (a.size() != b.size() || a.empty()) return 0.0f;
    double ab = 0, aa = 0, bb = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        ab += double(a[i]) * b[i];
        aa += double(a[i]) * a[i];
        bb += double(b[i]) * b[i];
    }
    if (aa <= 0 || bb <= 0) return 0.0f;
    return static_cast<float>(ab / std::sqrt(aa * bb));
}

float calibrate(float cos, float scale, float offset) {
    if (!std::isfinite(cos)) return 0.0f;
    const double s = 1.0 / (1.0 + std::exp(-double(scale) * (double(cos) - offset)));
    return static_cast<float>(std::clamp(s, 0.0, 1.0));
}

namespace {
constexpr char kMagic[4] = {'F', 'R', 'T', '1'};
}

// "FRT1" | version length (1 byte) | version | dimension (2 bytes LE) | float32 LE values
std::vector<uint8_t> encode_template(const std::string &model_version, const std::vector<float> &embedding) {
    std::vector<uint8_t> out(kMagic, kMagic + 4);
    out.push_back(static_cast<uint8_t>(model_version.size()));
    out.insert(out.end(), model_version.begin(), model_version.end());
    out.push_back(static_cast<uint8_t>(embedding.size() & 0xff));
    out.push_back(static_cast<uint8_t>(embedding.size() >> 8));
    for (float f : embedding) {
        uint32_t bits;
        std::memcpy(&bits, &f, 4);
        for (int i = 0; i < 4; ++i) out.push_back(static_cast<uint8_t>(bits >> (8 * i)));
        bits = 0;
    }
    return out;
}

bool decode_template(const uint8_t *data, size_t length, const std::string &model_version, int dim,
                     std::vector<float> *out) {
    out->clear();
    if (!data || length < 7 || std::memcmp(data, kMagic, 4) != 0) return false;
    const size_t vlen = data[4];
    if (length < 5 + vlen + 2) return false;
    if (std::string(reinterpret_cast<const char *>(data + 5), vlen) != model_version) return false;
    const size_t d = data[5 + vlen] | (size_t(data[6 + vlen]) << 8);
    if (static_cast<int>(d) != dim || length != 7 + vlen + 4 * d) return false;
    out->resize(d);
    const uint8_t *p = data + 7 + vlen;
    for (size_t i = 0; i < d; ++i, p += 4) {
        const uint32_t bits = uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 | uint32_t(p[3]) << 24;
        float f;
        std::memcpy(&f, &bits, 4);
        if (!std::isfinite(f)) {
            wipe(*out);
            return false;
        }
        (*out)[i] = f;
    }
    return true;
}

void wipe(void *p, size_t n) {
    volatile uint8_t *v = static_cast<volatile uint8_t *>(p);
    while (n--) *v++ = 0;
}

}  // namespace fr
