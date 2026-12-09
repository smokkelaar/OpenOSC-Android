// Host unit tests for the DSP library: cmake -S dsp -B dsp/build-host -DOPENOSC_DSP_TESTS=ON
#include "openosc/dsp.hpp"

#include <cmath>
#include <cstdio>
#include <string>
#include <vector>

using namespace openosc::dsp;

static int failures = 0;
#define CHECK(cond)                                                                    \
    do {                                                                               \
        if (!(cond)) {                                                                 \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);                \
            ++failures;                                                                \
        }                                                                              \
    } while (0)
#define CHECK_NEAR(a, b, tol)                                                          \
    do {                                                                               \
        const double va = (a), vb = (b);                                               \
        if (!(std::abs(va - vb) <= (tol))) {                                           \
            std::printf("FAIL %s:%d: %s = %g, expected %g +- %g\n", __FILE__, __LINE__, #a, va, vb, double(tol)); \
            ++failures;                                                                \
        }                                                                              \
    } while (0)

static const double kPi = 3.14159265358979323846;

static void testSpectrum()
{
    const int n = 4096;
    const double fs = 100e3, f = 1000.0, amp = 1.0;
    std::vector<float> x(n), out(n / 2 + 1);
    for (int i = 0; i < n; ++i)
        x[i] = float(amp * std::sin(2 * kPi * f * i / fs) + 0.25);
    SpectrumInfo s = spectrumDbv(x.data(), n, 1.0 / fs, Window::Hann, out.data());
    CHECK(s.bins == n / 2 + 1);
    CHECK_NEAR(s.binHz, fs / n, 1e-9);
    CHECK_NEAR(s.peakHz, f, s.binHz * 0.5);
    s = spectrumDbv(x.data(), n, 1.0 / fs, Window::FlatTop, out.data());
    CHECK_NEAR(s.peakDbv, 20 * std::log10(amp / std::sqrt(2.0)), 0.1);
    CHECK_NEAR(out[0], 20 * std::log10(0.25), 0.2); // DC
}

static void testResample()
{
    const int n = 200;
    const double dt = 1.0, f = 0.2; // 5 samples per period
    std::vector<float> x(n);
    for (int i = 0; i < n; ++i)
        x[i] = float(std::sin(2 * kPi * f * i * dt));
    const int m = 1000;
    std::vector<float> y(m);
    const double outT0 = 50.0, outDt = 0.1;
    sincResample(x.data(), n, 0.0, dt, outT0, outDt, y.data(), m);
    double worst = 0.0;
    for (int k = 0; k < m; ++k) {
        const double t = outT0 + k * outDt;
        worst = std::max(worst, std::abs(y[k] - std::sin(2 * kPi * f * t)));
    }
    CHECK(worst < 0.03);
    // Passes through samples.
    sincResample(x.data(), n, 0.0, dt, 60.0, 1.0, y.data(), 10);
    for (int k = 0; k < 10; ++k)
        CHECK_NEAR(y[k], x[60 + k], 1e-6);
    const double tc = findCrossing(x.data(), n, 0.0, dt, 0.0f, true, 1);
    CHECK_NEAR(tc, 5.0, 0.1);
}

static void testMeasureSquare()
{
    const double fs = 1e6, f = 1000.0, duty = 0.3;
    const int n = 10000;
    std::vector<float> x(n);
    for (int i = 0; i < n; ++i) {
        const double ph = std::fmod(i / fs * f, 1.0);
        x[i] = ph < duty ? 3.3f : 0.0f;
    }
    double m[MeasCount];
    measureAll(x.data(), n, 1.0 / fs, m);
    CHECK_NEAR(m[MeasFreq], f, 1.0);
    CHECK_NEAR(m[MeasDuty], 30.0, 0.5);
    CHECK_NEAR(m[MeasTop], 3.3, 0.02);
    CHECK_NEAR(m[MeasBase], 0.0, 0.02);
    CHECK_NEAR(m[MeasVpp], 3.3, 1e-6);
    CHECK_NEAR(m[MeasPosWidth], 300e-6, 2e-6);
    CHECK_NEAR(m[MeasCycles], 10.0, 1.0);
}

static void testMeasureSine()
{
    const double fs = 1e6, f = 2500.0;
    const int n = 20000;
    std::vector<float> x(n);
    for (int i = 0; i < n; ++i)
        x[i] = float(std::sin(2 * kPi * f * i / fs));
    double m[MeasCount];
    measureAll(x.data(), n, 1.0 / fs, m);
    CHECK_NEAR(m[MeasFreq], f, 1.0);
    CHECK_NEAR(m[MeasVpp], 2.0, 1e-3);
    CHECK_NEAR(m[MeasRms], 1.0 / std::sqrt(2.0), 2e-3);
    CHECK_NEAR(m[MeasMean], 0.0, 2e-3);
}

static void testRiseTime()
{
    // 10 us linear edges: 10-90 % rise = 8 us.
    const double fs = 10e6;
    const int n = 20000;
    std::vector<float> x(n);
    for (int i = 0; i < n; ++i) {
        const double t = std::fmod(i / fs, 1e-3);
        double v;
        if (t < 10e-6)
            v = t / 10e-6;
        else if (t < 500e-6)
            v = 1.0;
        else if (t < 510e-6)
            v = 1.0 - (t - 500e-6) / 10e-6;
        else
            v = 0.0;
        x[i] = float(v);
    }
    double m[MeasCount];
    measureAll(x.data(), n, 1.0 / fs, m);
    CHECK_NEAR(m[MeasRise], 8e-6, 0.3e-6);
    CHECK_NEAR(m[MeasFall], 8e-6, 0.3e-6);
    CHECK_NEAR(m[MeasDuty], 50.0, 1.0);
}

static void testDelay()
{
    const double fs = 1e6, f = 1000.0;
    const int n = 5000;
    std::vector<float> a(n), b(n);
    for (int i = 0; i < n; ++i) {
        a[i] = float(std::sin(2 * kPi * f * i / fs));
        b[i] = float(std::sin(2 * kPi * f * i / fs - kPi / 2)); // b lags by 90 degrees
    }
    double d[2];
    measureDelay(a.data(), b.data(), n, 1.0 / fs, d);
    CHECK_NEAR(d[0], 250e-6, 3e-6);
    CHECK_NEAR(d[1], 90.0, 1.5);
}

static std::vector<float> uartSignal(const std::string &text, double baud, double fs, int &n)
{
    const int spb = int(fs / baud);
    std::vector<float> v;
    for (int i = 0; i < spb * 3; ++i)
        v.push_back(3.3f);
    for (unsigned char c : text) {
        std::vector<int> bits = {0};
        for (int b = 0; b < 8; ++b)
            bits.push_back((c >> b) & 1);
        bits.push_back(1);
        for (int bit : bits)
            for (int i = 0; i < spb; ++i)
                v.push_back(bit ? 3.3f : 0.0f);
        for (int i = 0; i < spb / 2; ++i)
            v.push_back(3.3f);
    }
    for (int i = 0; i < spb * 3; ++i)
        v.push_back(3.3f);
    n = int(v.size());
    return v;
}

static void testUart()
{
    int n = 0;
    const double baud = 115200, fs = baud * 10;
    std::vector<float> v = uartSignal("Hi!", baud, fs, n);
    DecodedEvent ev[16];
    UartConfig cfg;
    cfg.baud = baud;
    const int count = decodeUart(v.data(), n, 1.0 / fs, 1.65f, cfg, ev, 16);
    CHECK(count == 3);
    if (count == 3) {
        CHECK(ev[0].value == 'H');
        CHECK(ev[1].value == 'i');
        CHECK(ev[2].value == '!');
        CHECK(ev[0].flags == 0);
    }
}

struct I2cGen {
    std::vector<float> scl, sda;
    int q = 10; // samples per quarter bit
    void hold(bool c, bool d, int samples)
    {
        for (int i = 0; i < samples; ++i) {
            scl.push_back(c ? 3.3f : 0.0f);
            sda.push_back(d ? 3.3f : 0.0f);
        }
    }
    void start()
    {
        hold(true, true, 2 * q);
        hold(true, false, q);
        hold(false, false, q);
    }
    void stop()
    {
        hold(false, false, q);
        hold(true, false, q);
        hold(true, true, 2 * q);
    }
    void bit(bool b)
    {
        hold(false, b, q);
        hold(true, b, 2 * q);
        hold(false, b, q);
    }
    void byte(int value, bool ack)
    {
        for (int i = 7; i >= 0; --i)
            bit((value >> i) & 1);
        bit(!ack);
    }
};

static void testI2c()
{
    I2cGen g;
    g.start();
    g.byte(0x50 << 1, true);
    g.byte(0xA5, true);
    g.byte(0x3C, false);
    g.stop();
    DecodedEvent ev[16];
    const int n = int(g.scl.size());
    const int count = decodeI2c(g.scl.data(), g.sda.data(), n, 1e-6, 1.65f, 1.65f, ev, 16);
    CHECK(count == 5);
    if (count == 5) {
        CHECK(ev[0].kind == EvI2cStart);
        CHECK(ev[1].kind == EvI2cAddress && ev[1].value == 0x50 && !(ev[1].flags & FlagReadBit) &&
              !(ev[1].flags & FlagNack));
        CHECK(ev[2].kind == EvData && ev[2].value == 0xA5);
        CHECK(ev[3].kind == EvData && ev[3].value == 0x3C && (ev[3].flags & FlagNack));
        CHECK(ev[4].kind == EvI2cStop);
    }
}

static void testSpi()
{
    // Mode 0: data changes on the falling edge, sampled on the rising edge.
    std::vector<float> sck, mosi;
    const int half = 5;
    auto idle = [&](int s) {
        for (int i = 0; i < s; ++i) {
            sck.push_back(0.0f);
            mosi.push_back(0.0f);
        }
    };
    auto byte = [&](int value) {
        for (int b = 7; b >= 0; --b) {
            const float d = ((value >> b) & 1) ? 3.3f : 0.0f;
            for (int i = 0; i < half; ++i) {
                sck.push_back(0.0f);
                mosi.push_back(d);
            }
            for (int i = 0; i < half; ++i) {
                sck.push_back(3.3f);
                mosi.push_back(d);
            }
        }
    };
    idle(20);
    byte(0x3C);
    byte(0xC3);
    idle(100);
    byte(0x81);
    idle(20);
    DecodedEvent ev[8];
    SpiConfig cfg;
    const int count = decodeSpi(sck.data(), mosi.data(), int(sck.size()), 1e-6, 1.65f, 1.65f, cfg, ev, 8);
    CHECK(count == 3);
    if (count == 3) {
        CHECK(ev[0].value == 0x3C);
        CHECK(ev[1].value == 0xC3);
        CHECK(ev[2].value == 0x81);
    }
}

static void testMath()
{
    const float a[4] = {1, 2, 3, 4}, b[4] = {4, 3, 2, 1};
    float out[4];
    mathChannel(a, b, 4, 1.0, MathOp::Add, out);
    CHECK(out[0] == 5 && out[3] == 5);
    mathChannel(a, b, 4, 1.0, MathOp::Sub, out);
    CHECK(out[0] == -3 && out[3] == 3);
    mathChannel(a, b, 4, 1.0, MathOp::Mul, out);
    CHECK(out[1] == 6);
    mathChannel(a, nullptr, 4, 1.0, MathOp::Derive, out);
    CHECK_NEAR(out[1], 1.0, 1e-6);
    float acc[4] = {0, 0, 0, 0};
    averageInto(acc, a, 4, 1);
    CHECK(acc[2] == 3);
    averageInto(acc, b, 4, 2);
    CHECK_NEAR(acc[2], 2.5, 1e-6);
}

int main()
{
    testSpectrum();
    testResample();
    testMeasureSquare();
    testMeasureSine();
    testRiseTime();
    testDelay();
    testUart();
    testI2c();
    testSpi();
    testMath();
    if (failures) {
        std::printf("%d check(s) failed\n", failures);
        return 1;
    }
    std::printf("all DSP tests passed\n");
    return 0;
}
