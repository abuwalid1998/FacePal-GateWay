// Five-point similarity alignment (rotation, uniform scale, shift; no reflection) onto the
// 112 x 112 reference layout that common face embedding models expect.
#include <cmath>

#include "core.hpp"

namespace fr {

const fr_point kReference[5] = {
    {38.2946f, 51.6963f}, {73.5318f, 51.5014f}, {56.0252f, 71.7366f}, {41.5493f, 92.3655f}, {70.7299f, 92.2041f}};

fr_point Similarity::apply(fr_point p) const {
    return {static_cast<float>(a * p.x - b * p.y + tx), static_cast<float>(b * p.x + a * p.y + ty)};
}

fr_point Similarity::invert(fr_point p) const {
    const double det = a * a + b * b;
    const double u = p.x - tx, v = p.y - ty;
    return {static_cast<float>((a * u + b * v) / det), static_cast<float>((-b * u + a * v) / det)};
}

Similarity estimate_similarity(const fr_point *src, const fr_point *dst, int n) {
    // Closed-form least squares (Umeyama, 2D, no reflection) on centred points.
    double sx = 0, sy = 0, dx = 0, dy = 0;
    for (int i = 0; i < n; ++i) {
        sx += src[i].x;
        sy += src[i].y;
        dx += dst[i].x;
        dy += dst[i].y;
    }
    sx /= n;
    sy /= n;
    dx /= n;
    dy /= n;
    double num_a = 0, num_b = 0, den = 0;
    for (int i = 0; i < n; ++i) {
        const double xs = src[i].x - sx, ys = src[i].y - sy, xd = dst[i].x - dx, yd = dst[i].y - dy;
        num_a += xs * xd + ys * yd;
        num_b += xs * yd - ys * xd;
        den += xs * xs + ys * ys;
    }
    Similarity s;
    if (den <= 1e-12) return s;
    s.a = num_a / den;
    s.b = num_b / den;
    s.tx = dx - (s.a * sx - s.b * sy);
    s.ty = dy - (s.b * sx + s.a * sy);
    return s;
}

void align(const fr_frame &f, const fr_face &face, uint8_t *out) {
    const Similarity s = estimate_similarity(face.landmarks, kReference, 5);
    for (int v = 0; v < FR_ALIGNED_SIZE; ++v) {
        for (int u = 0; u < FR_ALIGNED_SIZE; ++u) {
            const fr_point src = s.invert({static_cast<float>(u), static_cast<float>(v)});
            const Rgb c = sample(f, src.x, src.y);
            uint8_t *p = out + (static_cast<size_t>(v) * FR_ALIGNED_SIZE + u) * 3;
            p[0] = static_cast<uint8_t>(std::lround(c.r));
            p[1] = static_cast<uint8_t>(std::lround(c.g));
            p[2] = static_cast<uint8_t>(std::lround(c.b));
        }
    }
}

}  // namespace fr
