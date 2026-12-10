// OpenOSC Android - phone-side signal processing.
//
// Everything here works on float volts and a fixed sample interval. The library is
// plain C++17 so it builds for Android (through the NDK, called over JNI) and for
// the host (unit tests). No allocation happens in the per-sample loops; callers pass
// output buffers.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace openosc::dsp {

// ---------------------------------------------------------------- spectrum

enum class Window : int { Rect = 0, Hann = 1, Hamming = 2, Blackman = 3, FlatTop = 4 };

struct SpectrumInfo {
    int bins = 0;          // output bins written, DC included
    double binHz = 0.0;    // spacing between bins
    double peakHz = 0.0;   // strongest bin above DC (parabolic interpolation)
    double peakDbv = -300; // its level, dBV RMS
};

// Largest power of two <= n (n >= 1).
int floorPow2(int n);

// Magnitude spectrum of n real samples (n is cut to a power of two, at most 1 << 20)
// in dBV RMS per bin. out needs room for n/2 + 1 values.
SpectrumInfo spectrumDbv(const float *samples, int n, double dt, Window window, float *out);

// In-place complex radix-2 FFT, n a power of two. re/im length n.
void fft(double *re, double *im, int n, bool inverse);

// ---------------------------------------------------------------- reconstruction

// sin(x)/x (Lanczos, 10 lobes) reconstruction: out[k] is the band-limited curve at
// time outT0 + k*outDt, for input samples at srcT0 + i*srcDt. Points outside the input
// span repeat the nearest end value. Passes through every input sample.
void sincResample(const float *src, int srcCount, double srcT0, double srcDt,
                  double outT0, double outDt, float *out, int outCount);

// Linear interpolation between samples, same contract as sincResample.
void linearResample(const float *src, int srcCount, double srcT0, double srcDt,
                    double outT0, double outDt, float *out, int outCount);

// Time of the first crossing of `level` in the given direction at or after index
// `from`, refined between samples. Returns NaN if there is none.
double findCrossing(const float *v, int n, double t0, double dt, float level, bool rising, int from);

// ---------------------------------------------------------------- measurements

enum Meas : int {
    MeasFreq = 0, MeasPeriod, MeasVpp, MeasMin, MeasMax, MeasMean, MeasRms, MeasAcRms,
    MeasTop, MeasBase, MeasAmplitude, MeasDuty, MeasPosWidth, MeasNegWidth,
    MeasRise, MeasFall, MeasOvershoot, MeasPreshoot, MeasCycles, MeasCount
};

// Every measurement over n samples spaced dt apart. Values that cannot be computed
// (too few edges, flat signal) are NaN. out must hold MeasCount doubles.
void measureAll(const float *v, int n, double dt, double *out);

// Cross measurements between two channels of equal length and timing.
// out[0] = delay from a's first rising mid-level crossing to b's next one (s),
// out[1] = phase of b relative to a (degrees, -180..180). NaN when undefined.
void measureDelay(const float *a, const float *b, int n, double dt, double *out);

// ---------------------------------------------------------------- math channels

enum class MathOp : int { Add = 0, Sub = 1, Mul = 2, Div = 3, Integrate = 4, Derive = 5, Invert = 6 };

// out[i] = a[i] op b[i] (b may be null for the unary operations).
void mathChannel(const float *a, const float *b, int n, double dt, MathOp op, float *out);

// Running average: acc = acc + (x - acc) / count (count >= 1), elementwise.
void averageInto(float *acc, const float *x, int n, int count);

// ---------------------------------------------------------------- protocol decoding

// One decoded item. Times are seconds from the start of the input (index 0).
struct DecodedEvent {
    double tStart = 0.0;
    double tEnd = 0.0;
    int32_t value = 0;   // data byte/word, I2C address (7-bit), or -1
    int32_t kind = 0;    // see EventKind
    int32_t flags = 0;   // see EventFlags
};

enum EventKind : int32_t {
    EvData = 0,       // UART/SPI data, I2C data byte
    EvI2cStart = 1,
    EvI2cStop = 2,
    EvI2cAddress = 3, // value = 7-bit address, flags bit ReadBit = read
    EvI2cRepeatedStart = 4,
};

enum EventFlags : int32_t {
    FlagParityError = 1,
    FlagFramingError = 2,
    FlagNack = 4,
    FlagReadBit = 8,
    FlagBreak = 16,
};

struct UartConfig {
    double baud = 115200.0;
    int dataBits = 8;      // 5..9
    int parity = 0;        // 0 none, 1 odd, 2 even
    double stopBits = 1.0; // 1, 1.5, 2
    bool invert = false;   // idle low (RS-232 levels after inversion)
    bool msbFirst = false;
};

// Decodes UART frames from one channel thresholded at `threshold` volts.
int decodeUart(const float *v, int n, double dt, float threshold, const UartConfig &cfg,
               DecodedEvent *out, int maxEvents);

// Decodes I2C from SCL and SDA.
int decodeI2c(const float *scl, const float *sda, int n, double dt, float thrScl, float thrSda,
              DecodedEvent *out, int maxEvents);

struct SpiConfig {
    int cpol = 0;          // clock idle level
    int cpha = 0;          // 0: sample on the first edge, 1: on the second
    int bits = 8;          // 4..32
    bool msbFirst = true;
    double frameGap = 0.0; // s of idle clock that resets the bit counter (0: auto)
};

// Decodes SPI from a clock and one data line (MOSI or MISO).
int decodeSpi(const float *sck, const float *data, int n, double dt, float thrSck, float thrData,
              const SpiConfig &cfg, DecodedEvent *out, int maxEvents);

} // namespace openosc::dsp
