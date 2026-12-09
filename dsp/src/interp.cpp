#include "openosc/dsp.hpp"

#include <algorithm>
#include <cmath>
#include <limits>
#include <vector>

namespace openosc::dsp {
namespace {
// Lanczos-windowed sinc from a table (the same kernel as the zoyi_gui desktop app,
// MIT licensed): 10 lobes, 512 steps per unit.
struct Kernel {
    static constexpr int kLobes = 10;
    static constexpr int kRes = 512;
    std::vector<float> tab;
    Kernel() : tab(size_t(kLobes * kRes + 2), 0.0f)
    {
        const double pi = std::acos(-1.0);
        tab[0] = 1.0f;
        for (size_t i = 1; i < tab.size(); ++i) {
            const double x = double(i) / kRes;
            const double px = pi * x;
            tab[i] = float((std::sin(px) / px) * (std::sin(px / kLobes) / (px / kLobes)));
        }
    }
    float at(double d) const
    {
        if (d >= kLobes)
            return 0.0f;
        const double u = d * kRes;
        const int i = int(u);
        return tab[size_t(i)] + (tab[size_t(i) + 1] - tab[size_t(i)]) * float(u - i);
    }
    static const Kernel &instance()
    {
        static const Kernel k;
        return k;
    }
};
} // namespace

void sincResample(const float *src, int srcCount, double srcT0, double srcDt,
                  double outT0, double outDt, float *out, int outCount)
{
    if (!out || outCount <= 0)
        return;
    if (!src || srcCount <= 0 || !(srcDt > 0.0)) {
        std::fill(out, out + outCount, 0.0f);
        return;
    }
    const Kernel &kernel = Kernel::instance();
    const double last = double(srcCount - 1);
    for (int k = 0; k < outCount; ++k) {
        const double u = (outT0 + double(k) * outDt - srcT0) / srcDt;
        if (u <= 0.0) {
            out[k] = src[0];
            continue;
        }
        if (u >= last) {
            out[k] = src[srcCount - 1];
            continue;
        }
        const double fl = std::floor(u);
        if (u - fl < 1e-9) { // on a sample: the curve passes through it
            out[k] = src[int(fl)];
            continue;
        }
        const int k0 = std::max(0, int(fl) - Kernel::kLobes);
        const int k1 = std::min(srcCount - 1, int(fl) + 1 + Kernel::kLobes);
        double y = 0.0, wsum = 0.0;
        for (int i = k0; i <= k1; ++i) {
            const double w = kernel.at(std::abs(u - double(i)));
            y += double(src[i]) * w;
            wsum += w;
        }
        out[k] = wsum > 1e-6 ? float(y / wsum) : src[int(fl)];
    }
}

void linearResample(const float *src, int srcCount, double srcT0, double srcDt,
                    double outT0, double outDt, float *out, int outCount)
{
    if (!out || outCount <= 0)
        return;
    if (!src || srcCount <= 0 || !(srcDt > 0.0)) {
        std::fill(out, out + outCount, 0.0f);
        return;
    }
    const double last = double(srcCount - 1);
    for (int k = 0; k < outCount; ++k) {
        const double u = (outT0 + double(k) * outDt - srcT0) / srcDt;
        if (u <= 0.0)
            out[k] = src[0];
        else if (u >= last)
            out[k] = src[srcCount - 1];
        else {
            const int i = int(u);
            const float f = float(u - i);
            out[k] = src[i] + (src[i + 1] - src[i]) * f;
        }
    }
}

double findCrossing(const float *v, int n, double t0, double dt, float level, bool rising, int from)
{
    for (int i = std::max(1, from + 1); i < n; ++i) {
        const float a = v[i - 1], b = v[i];
        const bool hit = rising ? (a < level && b >= level) : (a > level && b <= level);
        if (hit) {
            const double f = (b != a) ? double(level - a) / double(b - a) : 0.0;
            return t0 + (double(i - 1) + f) * dt;
        }
    }
    return std::numeric_limits<double>::quiet_NaN();
}

} // namespace openosc::dsp
