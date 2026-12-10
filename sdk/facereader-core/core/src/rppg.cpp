// Pulse from the colour of the skin (remote photoplethysmography).
//
// Each usable frame adds the mean colour of the forehead and both cheeks. The colour series goes
// through the plane-orthogonal-to-skin projection (Wang, den Brinker, Stuijk and de Haan,
// "Algorithmic principles of remote PPG", IEEE TBME 2017). The projection cancels changes in
// brightness and keeps the small colour change of blood volume. The score is how much of the
// projected signal one sinusoid between 42 and 180 beats a minute explains (least squares, R^2),
// mapped through a logistic. Over a 1.2 s capture a spectral peak is too coarse to measure; a fit
// is not. The heart rate itself is never output.
#include <algorithm>
#include <cmath>

#include "core.hpp"

namespace fr {

namespace {
constexpr double kPi = 3.14159265358979323846;
constexpr double kWindowSeconds = 1.6;  // the POS paper's window
constexpr double kScoreCentre = 0.50;   // R^2 at which the score is 0.5: starting values, see the model card
constexpr double kScoreWidth = 0.06;

void add_rect(const fr_frame &f, double cx, double cy, double hw, double hh, int step, Rgb &sum, int &n) {
    for (int y = static_cast<int>(cy - hh); y <= static_cast<int>(cy + hh); y += step) {
        for (int x = static_cast<int>(cx - hw); x <= static_cast<int>(cx + hw); x += step) {
            if (x < 0 || y < 0 || x >= f.width || y >= f.height) continue;
            const Rgb c = pixel(f, x, y);
            const double l = luma(c);
            if (l < 25 || l > 240) continue;  // shadows and specular highlights carry no pulse
            sum.r += c.r;
            sum.g += c.g;
            sum.b += c.b;
            ++n;
        }
    }
}

void detrend(const std::vector<double> &t, std::vector<double> &s) {
    const size_t n = s.size();
    double mt = 0, ms = 0;
    for (size_t i = 0; i < n; ++i) {
        mt += t[i];
        ms += s[i];
    }
    mt /= n;
    ms /= n;
    double num = 0, den = 0;
    for (size_t i = 0; i < n; ++i) {
        num += (t[i] - mt) * (s[i] - ms);
        den += (t[i] - mt) * (t[i] - mt);
    }
    const double slope = den > 0 ? num / den : 0;
    for (size_t i = 0; i < n; ++i) s[i] -= ms + slope * (t[i] - mt);
}
}  // namespace

void ColourTrace::clear() {
    std::fill(rgb.begin(), rgb.end(), Rgb{});
    t.clear();
    rgb.clear();
}

Rgb skin_mean(const fr_frame &f, const fr_face &face, bool *ok) {
    const fr_point &le = face.landmarks[0], &re = face.landmarks[1], &ml = face.landmarks[3], &mr = face.landmarks[4];
    const double d = std::hypot(re.x - le.x, re.y - le.y);
    const double mx = (le.x + re.x) / 2, my = (le.y + re.y) / 2;
    const int step = std::max(1, static_cast<int>(d / 20));
    Rgb sum;
    int n = 0;
    add_rect(f, mx, my - 0.55 * d, 0.45 * d, 0.17 * d, step, sum, n);                      // forehead
    add_rect(f, le.x, le.y + 0.55 * (ml.y - le.y), 0.18 * d, 0.15 * d, step, sum, n);      // cheek
    add_rect(f, re.x, re.y + 0.55 * (mr.y - re.y), 0.18 * d, 0.15 * d, step, sum, n);      // cheek
    *ok = n >= 20;
    if (!*ok) return {};
    return {sum.r / n, sum.g / n, sum.b / n};
}

Rgb background_mean(const fr_frame &f, const fr_face &face, bool *ok) {
    const double margin = 0.15 * (face.right - face.left);
    Rgb sum;
    int n = 0;
    for (int y = std::max(0, static_cast<int>(face.top)); y < std::min(f.height, static_cast<int>(face.bottom));
         y += 4) {
        for (int x = 0; x < f.width; x += 4) {
            if (x > face.left - margin && x < face.right + margin) continue;
            const Rgb c = pixel(f, x, y);
            sum.r += c.r;
            sum.g += c.g;
            sum.b += c.b;
            ++n;
        }
    }
    *ok = n >= 50;
    if (!*ok) return {};
    return {sum.r / n, sum.g / n, sum.b / n};
}

std::vector<double> pos_signal(const ColourTrace &trace) {
    const size_t n = trace.size();
    if (n < 8 || trace.t.back() <= trace.t.front()) return {};
    const double fps = (n - 1) / (trace.t.back() - trace.t.front());
    const size_t len = std::clamp<size_t>(static_cast<size_t>(std::lround(kWindowSeconds * fps)), 8, n);
    std::vector<double> h(n, 0.0), s1(len), s2(len);
    for (size_t end = len - 1; end < n; ++end) {
        const size_t start = end + 1 - len;
        double mr = 0, mg = 0, mb = 0;
        for (size_t i = start; i <= end; ++i) {
            mr += trace.rgb[i].r;
            mg += trace.rgb[i].g;
            mb += trace.rgb[i].b;
        }
        mr /= len;
        mg /= len;
        mb /= len;
        if (mr <= 1e-6 || mg <= 1e-6 || mb <= 1e-6) continue;
        double m1 = 0, m2 = 0;
        for (size_t i = 0; i < len; ++i) {
            const Rgb &c = trace.rgb[start + i];
            const double r = c.r / mr, g = c.g / mg, b = c.b / mb;
            s1[i] = g - b;
            s2[i] = g + b - 2 * r;
            m1 += s1[i];
            m2 += s2[i];
        }
        m1 /= len;
        m2 /= len;
        double v1 = 0, v2 = 0;
        for (size_t i = 0; i < len; ++i) {
            v1 += (s1[i] - m1) * (s1[i] - m1);
            v2 += (s2[i] - m2) * (s2[i] - m2);
        }
        const double alpha = v2 > 1e-18 ? std::sqrt(v1 / v2) : 0.0;
        double mh = 0;
        for (size_t i = 0; i < len; ++i) mh += s1[i] + alpha * s2[i];
        mh /= len;
        for (size_t i = 0; i < len; ++i) h[start + i] += s1[i] + alpha * s2[i] - mh;
    }
    detrend(trace.t, h);
    return h;
}

double periodicity(const std::vector<double> &t, const std::vector<double> &s, double fmin, double fmax) {
    const size_t n = s.size();
    if (n < 8 || t.size() != n) return 0;
    double ms = 0;
    for (double v : s) ms += v;
    ms /= n;
    double tss = 0;
    for (double v : s) tss += (v - ms) * (v - ms);
    if (tss <= 1e-18) return 0;
    std::vector<double> c(n), q(n);
    double best = 0;
    for (double f = fmin; f <= fmax + 1e-9; f += 0.01) {
        double mc = 0, mq = 0;
        for (size_t i = 0; i < n; ++i) {
            c[i] = std::cos(2 * kPi * f * t[i]);
            q[i] = std::sin(2 * kPi * f * t[i]);
            mc += c[i];
            mq += q[i];
        }
        mc /= n;
        mq /= n;
        double cc = 0, qq = 0, cq = 0, cy = 0, qy = 0;
        for (size_t i = 0; i < n; ++i) {
            const double ci = c[i] - mc, qi = q[i] - mq, yi = s[i] - ms;
            cc += ci * ci;
            qq += qi * qi;
            cq += ci * qi;
            cy += ci * yi;
            qy += qi * yi;
        }
        const double det = cc * qq - cq * cq;
        if (std::fabs(det) < 1e-12) continue;
        const double a = (cy * qq - qy * cq) / det, b = (qy * cc - cy * cq) / det;
        best = std::max(best, (a * cy + b * qy) / tss);
    }
    return std::clamp(best, 0.0, 1.0);
}

float pulse_score(const ColourTrace &face) {
    if (face.size() < 16 || face.t.back() - face.t.front() < 0.8) return 0.0f;
    const std::vector<double> h = pos_signal(face);
    const double r2 = periodicity(face.t, h, kPulseMinHz, kPulseMaxHz);
    return static_cast<float>(1.0 / (1.0 + std::exp(-(r2 - kScoreCentre) / kScoreWidth)));
}

}  // namespace fr
