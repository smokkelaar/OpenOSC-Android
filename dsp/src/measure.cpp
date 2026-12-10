#include "openosc/dsp.hpp"

#include <algorithm>
#include <cmath>
#include <limits>
#include <vector>

namespace openosc::dsp {
namespace {
constexpr double kNaN = std::numeric_limits<double>::quiet_NaN();

struct Levels {
    double min = 0, max = 0, top = 0, base = 0;
};

// Top and base from the histogram modes of the upper and lower part of the range, as
// bench scopes do: a square wave's flat tops win over its overshoot, a sine falls back
// to its extremes.
Levels levels(const float *v, int n)
{
    Levels l;
    l.min = l.max = v[0];
    for (int i = 1; i < n; ++i) {
        l.min = std::min(l.min, double(v[i]));
        l.max = std::max(l.max, double(v[i]));
    }
    l.top = l.max;
    l.base = l.min;
    const double span = l.max - l.min;
    if (!(span > 0.0))
        return l;
    constexpr int kBins = 256;
    int hist[kBins] = {};
    for (int i = 0; i < n; ++i) {
        int b = int((double(v[i]) - l.min) / span * (kBins - 1) + 0.5);
        hist[std::clamp(b, 0, kBins - 1)]++;
    }
    const int lowEnd = kBins * 2 / 5, highStart = kBins - lowEnd;
    int lo = 0, hi = kBins - 1;
    for (int b = 0; b < lowEnd; ++b)
        if (hist[b] > hist[lo])
            lo = b;
    for (int b = kBins - 1; b >= highStart; --b)
        if (hist[b] > hist[hi])
            hi = b;
    const int significant = std::max(3, n / 20);
    if (hist[lo] >= significant)
        l.base = l.min + span * double(lo) / (kBins - 1);
    if (hist[hi] >= significant)
        l.top = l.min + span * double(hi) / (kBins - 1);
    return l;
}

double crossAt(const float *v, int i, double level, double dt)
{
    // Linear crossing time between samples i-1 and i.
    const double a = v[i - 1], b = v[i];
    const double f = (b != a) ? (level - a) / (b - a) : 0.0;
    return (double(i - 1) + std::clamp(f, 0.0, 1.0)) * dt;
}

struct Edges {
    std::vector<double> rise, fall;   // mid-level crossing times
    std::vector<int> riseIdx, fallIdx;
};

Edges findEdges(const float *v, int n, double dt, double mid, double hyst)
{
    Edges e;
    const double hiT = mid + hyst, loT = mid - hyst;
    int state = 0; // 0 unknown, 1 high, -1 low
    int lastMidIdx = -1;
    for (int i = 0; i < n; ++i) {
        const double x = v[i];
        if (i > 0) {
            const double p = v[i - 1];
            if ((p < mid && x >= mid) || (p > mid && x <= mid))
                lastMidIdx = i;
        }
        if (x >= hiT && state != 1) {
            if (state == -1 && lastMidIdx > 0) {
                e.rise.push_back(crossAt(v, lastMidIdx, mid, dt));
                e.riseIdx.push_back(lastMidIdx);
            }
            state = 1;
        } else if (x <= loT && state != -1) {
            if (state == 1 && lastMidIdx > 0) {
                e.fall.push_back(crossAt(v, lastMidIdx, mid, dt));
                e.fallIdx.push_back(lastMidIdx);
            }
            state = -1;
        }
    }
    return e;
}

double edgeTime(const float *v, int n, double dt, int midIdx, double from, double to, bool rising,
                double maxSpan)
{
    // 10-90 (rising) or 90-10 (falling) transition time around a mid crossing.
    const int limit = std::max(2, int(maxSpan / dt));
    int i = midIdx;
    int steps = 0;
    while (i > 1 && steps < limit && (rising ? v[i - 1] > from : v[i - 1] < from)) {
        --i;
        ++steps;
    }
    if (steps >= limit || i <= 0)
        return kNaN;
    const double t0 = crossAt(v, i, from, dt);
    int j = midIdx;
    steps = 0;
    while (j < n && steps < limit && (rising ? v[j] < to : v[j] > to)) {
        ++j;
        ++steps;
    }
    if (steps >= limit || j >= n || j < 1)
        return kNaN;
    const double t1 = crossAt(v, j, to, dt);
    return t1 > t0 ? t1 - t0 : kNaN;
}
} // namespace

void measureAll(const float *v, int n, double dt, double *out)
{
    for (int k = 0; k < MeasCount; ++k)
        out[k] = kNaN;
    if (!v || n < 2 || !(dt > 0.0))
        return;
    double sum = 0.0, sq = 0.0;
    for (int i = 0; i < n; ++i) {
        sum += v[i];
        sq += double(v[i]) * v[i];
    }
    const double mean = sum / n;
    const double rms = std::sqrt(sq / n);
    const double var = std::max(0.0, sq / n - mean * mean);
    const Levels l = levels(v, n);
    out[MeasMin] = l.min;
    out[MeasMax] = l.max;
    out[MeasVpp] = l.max - l.min;
    out[MeasMean] = mean;
    out[MeasRms] = rms;
    out[MeasAcRms] = std::sqrt(var);
    out[MeasTop] = l.top;
    out[MeasBase] = l.base;
    const double amp = l.top - l.base;
    out[MeasAmplitude] = amp;
    if (!(amp > 0.0))
        return;
    out[MeasOvershoot] = std::max(0.0, (l.max - l.top) / amp * 100.0);
    out[MeasPreshoot] = std::max(0.0, (l.base - l.min) / amp * 100.0);

    const double mid = 0.5 * (l.top + l.base);
    const Edges e = findEdges(v, n, dt, mid, 0.1 * amp);
    out[MeasCycles] = double(e.rise.size());
    double period = kNaN;
    if (e.rise.size() >= 2)
        period = (e.rise.back() - e.rise.front()) / double(e.rise.size() - 1);
    else if (e.fall.size() >= 2)
        period = (e.fall.back() - e.fall.front()) / double(e.fall.size() - 1);
    if (period > 0.0) {
        out[MeasPeriod] = period;
        out[MeasFreq] = 1.0 / period;
    }
    // Pulse widths: each rise to the next fall, each fall to the next rise.
    double posSum = 0.0, negSum = 0.0;
    int posN = 0, negN = 0;
    size_t f = 0;
    for (double r : e.rise) {
        while (f < e.fall.size() && e.fall[f] <= r)
            ++f;
        if (f < e.fall.size()) {
            posSum += e.fall[f] - r;
            ++posN;
        }
    }
    size_t r = 0;
    for (double fl : e.fall) {
        while (r < e.rise.size() && e.rise[r] <= fl)
            ++r;
        if (r < e.rise.size()) {
            negSum += e.rise[r] - fl;
            ++negN;
        }
    }
    if (posN)
        out[MeasPosWidth] = posSum / posN;
    if (negN)
        out[MeasNegWidth] = negSum / negN;
    if (posN && negN)
        out[MeasDuty] = 100.0 * out[MeasPosWidth] / (out[MeasPosWidth] + out[MeasNegWidth]);
    else if (posN && period > 0.0)
        out[MeasDuty] = 100.0 * out[MeasPosWidth] / period;

    const double lo10 = l.base + 0.1 * amp, hi90 = l.base + 0.9 * amp;
    const double maxSpan = period > 0.0 ? 0.5 * period : double(n) * dt;
    double riseSum = 0.0, fallSum = 0.0;
    int riseN = 0, fallN = 0;
    for (int idx : e.riseIdx) {
        const double t = edgeTime(v, n, dt, idx, lo10, hi90, true, maxSpan);
        if (t == t) {
            riseSum += t;
            ++riseN;
        }
    }
    for (int idx : e.fallIdx) {
        const double t = edgeTime(v, n, dt, idx, hi90, lo10, false, maxSpan);
        if (t == t) {
            fallSum += t;
            ++fallN;
        }
    }
    if (riseN)
        out[MeasRise] = riseSum / riseN;
    if (fallN)
        out[MeasFall] = fallSum / fallN;
}

void measureDelay(const float *a, const float *b, int n, double dt, double *out)
{
    out[0] = out[1] = kNaN;
    if (!a || !b || n < 4 || !(dt > 0.0))
        return;
    const Levels la = levels(a, n), lb = levels(b, n);
    const double ampA = la.top - la.base, ampB = lb.top - lb.base;
    if (!(ampA > 0.0) || !(ampB > 0.0))
        return;
    const Edges ea = findEdges(a, n, dt, 0.5 * (la.top + la.base), 0.1 * ampA);
    const Edges eb = findEdges(b, n, dt, 0.5 * (lb.top + lb.base), 0.1 * ampB);
    if (ea.rise.empty() || eb.rise.empty())
        return;
    const double ta = ea.rise.front();
    const auto it = std::lower_bound(eb.rise.begin(), eb.rise.end(), ta);
    if (it == eb.rise.end())
        return;
    const double delay = *it - ta;
    out[0] = delay;
    if (ea.rise.size() >= 2) {
        const double period = (ea.rise.back() - ea.rise.front()) / double(ea.rise.size() - 1);
        double phase = std::fmod(delay / period * 360.0, 360.0);
        if (phase > 180.0)
            phase -= 360.0;
        out[1] = phase;
    }
}

void mathChannel(const float *a, const float *b, int n, double dt, MathOp op, float *out)
{
    if (!a || !out || n <= 0)
        return;
    switch (op) {
    case MathOp::Add:
        for (int i = 0; i < n; ++i)
            out[i] = a[i] + (b ? b[i] : 0.0f);
        break;
    case MathOp::Sub:
        for (int i = 0; i < n; ++i)
            out[i] = a[i] - (b ? b[i] : 0.0f);
        break;
    case MathOp::Mul:
        for (int i = 0; i < n; ++i)
            out[i] = a[i] * (b ? b[i] : 1.0f);
        break;
    case MathOp::Div:
        for (int i = 0; i < n; ++i) {
            const float d = b ? b[i] : 1.0f;
            out[i] = std::abs(d) > 1e-9f ? a[i] / d : 0.0f;
        }
        break;
    case MathOp::Integrate: {
        // Trapezoid rule, offset removed so a DC level does not run away.
        double mean = 0.0;
        for (int i = 0; i < n; ++i)
            mean += a[i];
        mean /= n;
        double acc = 0.0;
        out[0] = 0.0f;
        for (int i = 1; i < n; ++i) {
            acc += 0.5 * ((a[i - 1] - mean) + (a[i] - mean)) * dt;
            out[i] = float(acc);
        }
        break;
    }
    case MathOp::Derive:
        if (n == 1) {
            out[0] = 0.0f;
            break;
        }
        out[0] = float((a[1] - a[0]) / dt);
        for (int i = 1; i < n - 1; ++i)
            out[i] = float((a[i + 1] - a[i - 1]) / (2.0 * dt));
        out[n - 1] = float((a[n - 1] - a[n - 2]) / dt);
        break;
    case MathOp::Invert:
        for (int i = 0; i < n; ++i)
            out[i] = -a[i];
        break;
    }
}

void averageInto(float *acc, const float *x, int n, int count)
{
    if (!acc || !x || n <= 0)
        return;
    const float k = 1.0f / float(std::max(1, count));
    for (int i = 0; i < n; ++i)
        acc[i] += (x[i] - acc[i]) * k;
}

} // namespace openosc::dsp
