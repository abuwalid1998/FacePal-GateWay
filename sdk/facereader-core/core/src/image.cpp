// Pixel access for RGBA, BGRA and NV21 frames.
#include <algorithm>
#include <cmath>

#include "core.hpp"

namespace fr {

bool frame_ok(const fr_frame &f) {
    if (!f.data || f.width < 16 || f.height < 16 || f.width > 8192 || f.height > 8192) return false;
    switch (f.format) {
        case FR_PIXEL_RGBA8:
        case FR_PIXEL_BGRA8:
            return f.stride >= f.width * 4;
        case FR_PIXEL_NV21:
            return f.stride >= f.width && f.width % 2 == 0 && f.height % 2 == 0;
    }
    return false;
}

static inline double clamp255(double v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

Rgb pixel(const fr_frame &f, int x, int y) {
    x = std::clamp(x, 0, f.width - 1);
    y = std::clamp(y, 0, f.height - 1);
    switch (f.format) {
        case FR_PIXEL_RGBA8: {
            const uint8_t *p = f.data + static_cast<size_t>(y) * f.stride + static_cast<size_t>(x) * 4;
            return {double(p[0]), double(p[1]), double(p[2])};
        }
        case FR_PIXEL_BGRA8: {
            const uint8_t *p = f.data + static_cast<size_t>(y) * f.stride + static_cast<size_t>(x) * 4;
            return {double(p[2]), double(p[1]), double(p[0])};
        }
        case FR_PIXEL_NV21: {
            // Full-range BT.601, as Android camera frames use.
            const double Y = f.data[static_cast<size_t>(y) * f.stride + x];
            const uint8_t *vu = f.data + static_cast<size_t>(f.height) * f.stride +
                                static_cast<size_t>(y / 2) * f.stride + static_cast<size_t>(x / 2) * 2;
            const double V = vu[0] - 128.0, U = vu[1] - 128.0;
            return {clamp255(Y + 1.402 * V), clamp255(Y - 0.344136 * U - 0.714136 * V), clamp255(Y + 1.772 * U)};
        }
    }
    return {};
}

Rgb sample(const fr_frame &f, double x, double y) {
    if (x < 0 || y < 0 || x > f.width - 1 || y > f.height - 1) return {};
    const int x0 = static_cast<int>(x), y0 = static_cast<int>(y);
    const double fx = x - x0, fy = y - y0;
    const Rgb p00 = pixel(f, x0, y0), p10 = pixel(f, x0 + 1, y0), p01 = pixel(f, x0, y0 + 1),
              p11 = pixel(f, x0 + 1, y0 + 1);
    auto mix = [&](double a, double b, double c, double d) {
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy;
    };
    return {mix(p00.r, p10.r, p01.r, p11.r), mix(p00.g, p10.g, p01.g, p11.g), mix(p00.b, p10.b, p01.b, p11.b)};
}

double luma(const Rgb &c) { return 0.299 * c.r + 0.587 * c.g + 0.114 * c.b; }

uint64_t frame_hash(const fr_frame &f) {
    // FNV-1a over a sparse grid of the first plane: identical frames give identical hashes;
    // sensor noise makes real consecutive frames differ.
    uint64_t h = 1469598103934665603ULL;
    const int bpp = f.format == FR_PIXEL_NV21 ? 1 : 4;
    for (int y = 0; y < f.height; y += 7) {
        const uint8_t *row = f.data + static_cast<size_t>(y) * f.stride;
        for (int x = 0; x < f.width * bpp; x += 5) {
            h ^= row[x];
            h *= 1099511628211ULL;
        }
    }
    return h;
}

}  // namespace fr
