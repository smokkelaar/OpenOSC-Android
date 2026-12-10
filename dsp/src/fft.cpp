#include "openosc/dsp.hpp"

#include <algorithm>
#include <cmath>
#include <vector>

namespace openosc::dsp {
namespace {
constexpr double kPi = 3.14159265358979323846;

double windowAt(Window w, int i, int n)
{
    if (n <= 1)
        return 1.0;
    const double x = 2.0 * kPi * double(i) / double(n - 1);
    switch (w) {
    case Window::Hann:
        return 0.5 - 0.5 * std::cos(x);
    case Window::Hamming:
        return 0.54 - 0.46 * std::cos(x);
    case Window::Blackman:
        return 0.42 - 0.5 * std::cos(x) + 0.08 * std::cos(2.0 * x);
    case Window::FlatTop:
        return 0.21557895 - 0.41663158 * std::cos(x) + 0.277263158 * std::cos(2.0 * x) -
               0.083578947 * std::cos(3.0 * x) + 0.006947368 * std::cos(4.0 * x);
    case Window::Rect:
    default:
        return 1.0;
    }
}
} // namespace

int floorPow2(int n)
{
    int p = 1;
    while (p <= n / 2)
        p <<= 1;
    return p;
}

void fft(double *re, double *im, int n, bool inverse)
{
    // Bit reversal.
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1)
            j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        const double ang = 2.0 * kPi / double(len) * (inverse ? 1.0 : -1.0);
        const double wr = std::cos(ang), wi = std::sin(ang);
        const int half = len >> 1;
        for (int i = 0; i < n; i += len) {
            double cr = 1.0, ci = 0.0;
            for (int k = 0; k < half; ++k) {
                const int a = i + k, b = a + half;
                const double tr = re[b] * cr - im[b] * ci;
                const double ti = re[b] * ci + im[b] * cr;
                re[b] = re[a] - tr;
                im[b] = im[a] - ti;
                re[a] += tr;
                im[a] += ti;
                const double ncr = cr * wr - ci * wi;
                ci = cr * wi + ci * wr;
                cr = ncr;
            }
        }
    }
    if (inverse) {
        for (int i = 0; i < n; ++i) {
            re[i] /= n;
            im[i] /= n;
        }
    }
}

SpectrumInfo spectrumDbv(const float *samples, int n, double dt, Window window, float *out)
{
    SpectrumInfo info;
    if (!samples || !out || n < 4 || !(dt > 0.0))
        return info;
    n = std::min(floorPow2(n), 1 << 20);
    std::vector<double> re(static_cast<size_t>(n)), im(static_cast<size_t>(n), 0.0);
    double wsum = 0.0;
    for (int i = 0; i < n; ++i) {
        const double w = windowAt(window, i, n);
        wsum += w;
        re[size_t(i)] = double(samples[i]) * w;
    }
    fft(re.data(), im.data(), n, false);
    const double coherent = wsum > 0.0 ? wsum : double(n);
    const int bins = n / 2 + 1;
    info.bins = bins;
    info.binHz = 1.0 / (double(n) * dt);
    constexpr double kFloor = 1e-15;
    for (int k = 0; k < bins; ++k) {
        const double mag = std::hypot(re[size_t(k)], im[size_t(k)]);
        // DC and Nyquist are not split between positive and negative frequencies.
        const bool edge = k == 0 || k == n / 2;
        const double rms = edge ? mag / coherent : (2.0 * mag / coherent) / std::sqrt(2.0);
        out[k] = float(20.0 * std::log10(std::max(rms, kFloor)));
    }
    int best = -1;
    for (int k = 2; k < bins - 1; ++k)
        if (best < 0 || out[k] > out[best])
            best = k;
    if (best > 0) {
        const double a = out[best - 1], b = out[best], c = out[best + 1];
        const double denom = a - 2.0 * b + c;
        const double delta = std::abs(denom) > 1e-12 ? 0.5 * (a - c) / denom : 0.0;
        info.peakHz = (double(best) + std::clamp(delta, -0.5, 0.5)) * info.binHz;
        info.peakDbv = b - 0.25 * (a - c) * delta;
    }
    return info;
}

} // namespace openosc::dsp
