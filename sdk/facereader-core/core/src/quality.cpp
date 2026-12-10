// Is this frame good enough to use? Size, centring, pose, light and sharpness.
#include <algorithm>
#include <cmath>

#include "core.hpp"

namespace fr {

namespace {
constexpr double kMinFaceShare = 0.20;    // face width / shorter frame side
constexpr double kMaxCentreOffset = 0.20; // face centre from frame centre, share of each side
constexpr double kMaxRollDeg = 20.0;
constexpr double kMaxYaw = 0.35;          // nose offset from the eye midpoint, share of eye distance
constexpr double kMinLuma = 40, kMaxLuma = 220, kMinContrast = 10;
constexpr double kPi = 3.14159265358979323846;
}  // namespace

Quality check_geometry(const fr_frame &f, const fr_face &face) {
    const double w = face.right - face.left, h = face.bottom - face.top;
    if (w <= 0 || h <= 0) return Quality::Centre;
    if (w < kMinFaceShare * std::min(f.width, f.height)) return Quality::Closer;
    const double cx = (face.left + face.right) / 2, cy = (face.top + face.bottom) / 2;
    if (std::fabs(cx - f.width / 2.0) > kMaxCentreOffset * f.width ||
        std::fabs(cy - f.height / 2.0) > kMaxCentreOffset * f.height)
        return Quality::Centre;
    const fr_point &le = face.landmarks[0], &re = face.landmarks[1], &nose = face.landmarks[2];
    const double ex = re.x - le.x, ey = re.y - le.y;
    const double eye_dist = std::hypot(ex, ey);
    if (eye_dist < 8) return Quality::Closer;
    if (std::fabs(std::atan2(ey, ex) * 180 / kPi) > kMaxRollDeg) return Quality::Centre;
    const double mid_x = (le.x + re.x) / 2;
    if (std::fabs(nose.x - mid_x) / eye_dist > kMaxYaw) return Quality::Centre;
    return Quality::Ok;
}

Quality check_light(const fr_frame &f, const fr_face &face) {
    double sum = 0, sum2 = 0;
    int n = 0;
    const int step = std::max(1, static_cast<int>((face.right - face.left) / 24));
    for (int y = static_cast<int>(face.top); y < static_cast<int>(face.bottom); y += step) {
        for (int x = static_cast<int>(face.left); x < static_cast<int>(face.right); x += step) {
            const double l = luma(pixel(f, x, y));
            sum += l;
            sum2 += l * l;
            ++n;
        }
    }
    if (n == 0) return Quality::Light;
    const double mean = sum / n, sd = std::sqrt(std::max(0.0, sum2 / n - mean * mean));
    return (mean < kMinLuma || mean > kMaxLuma || sd < kMinContrast) ? Quality::Light : Quality::Ok;
}

double sharpness(const uint8_t *aligned) {
    constexpr int N = FR_ALIGNED_SIZE;
    auto g = [&](int x, int y) {
        const uint8_t *p = aligned + (static_cast<size_t>(y) * N + x) * 3;
        return 0.299 * p[0] + 0.587 * p[1] + 0.114 * p[2];
    };
    double sum = 0, sum2 = 0;
    int n = 0;
    for (int y = 1; y < N - 1; ++y) {
        for (int x = 1; x < N - 1; ++x) {
            const double lap = g(x - 1, y) + g(x + 1, y) + g(x, y - 1) + g(x, y + 1) - 4 * g(x, y);
            sum += lap;
            sum2 += lap * lap;
            ++n;
        }
    }
    const double mean = sum / n;
    return sum2 / n - mean * mean;
}

}  // namespace fr
