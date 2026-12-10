#include "openosc/dsp.hpp"

#include <algorithm>
#include <cmath>

namespace openosc::dsp {
namespace {
// Time of the crossing between i-1 and i (in seconds from index 0).
double edgeAt(const float *v, int i, float thr, double dt)
{
    const double a = v[i - 1], b = v[i];
    const double f = (b != a) ? (double(thr) - a) / (b - a) : 0.0;
    return (double(i - 1) + std::clamp(f, 0.0, 1.0)) * dt;
}

bool push(DecodedEvent *out, int &count, int max, const DecodedEvent &e)
{
    if (count >= max)
        return false;
    out[count++] = e;
    return true;
}
} // namespace

int decodeUart(const float *v, int n, double dt, float threshold, const UartConfig &cfg,
               DecodedEvent *out, int maxEvents)
{
    if (!v || !out || n < 4 || !(dt > 0.0) || !(cfg.baud > 0.0) || maxEvents <= 0)
        return 0;
    const double bitT = 1.0 / cfg.baud;
    if (bitT / dt < 2.5) // fewer than ~3 samples per bit cannot be decoded reliably
        return 0;
    const int dataBits = std::clamp(cfg.dataBits, 5, 9);
    auto level = [&](int i) -> int {
        const bool hi = v[i] >= threshold;
        return (hi != cfg.invert) ? 1 : 0;
    };
    auto sampleAt = [&](double t) -> int {
        const int i = int(std::lround(t / dt));
        if (i < 0 || i >= n)
            return -1;
        return level(i);
    };
    int count = 0;
    // Start only after the line has been idle (high) for at least one sample.
    int i = 1;
    while (i < n && level(i - 1) == 0)
        ++i;
    const double frameBits = 1.0 + dataBits + (cfg.parity ? 1.0 : 0.0) + cfg.stopBits;
    while (i < n) {
        if (!(level(i - 1) == 1 && level(i) == 0)) {
            ++i;
            continue;
        }
        const double tStart = cfg.invert ? edgeAt(v, i, threshold, dt) : edgeAt(v, i, threshold, dt);
        if (tStart + frameBits * bitT > double(n - 1) * dt)
            break; // the frame runs past the end of the capture
        if (sampleAt(tStart + 0.5 * bitT) != 0) { // glitch, not a start bit
            ++i;
            continue;
        }
        int value = 0, ones = 0;
        for (int b = 0; b < dataBits; ++b) {
            const int bit = sampleAt(tStart + (1.5 + b) * bitT);
            if (bit < 0)
                return count;
            ones += bit;
            if (cfg.msbFirst)
                value = (value << 1) | bit;
            else
                value |= bit << b;
        }
        int flags = 0;
        double pos = 1.0 + dataBits;
        if (cfg.parity) {
            const int p = sampleAt(tStart + (pos + 0.5) * bitT);
            const int total = ones + p;
            const bool ok = cfg.parity == 2 ? (total % 2 == 0) : (total % 2 == 1);
            if (!ok)
                flags |= FlagParityError;
            pos += 1.0;
        }
        const int stop = sampleAt(tStart + (pos + 0.5) * bitT);
        if (stop != 1) {
            flags |= FlagFramingError;
            if (value == 0)
                flags |= FlagBreak;
        }
        DecodedEvent e;
        e.tStart = tStart;
        e.tEnd = tStart + frameBits * bitT;
        e.value = value;
        e.kind = EvData;
        e.flags = flags;
        if (!push(out, count, maxEvents, e))
            break;
        // Resume at the middle of the stop bit so the next falling edge is the next start.
        i = std::max(i + 1, int((tStart + (pos + 0.5) * bitT) / dt));
        if (stop != 1) // after a break, wait for the line to return to idle
            while (i < n && level(i) == 0)
                ++i;
    }
    return count;
}

int decodeI2c(const float *scl, const float *sda, int n, double dt, float thrScl, float thrSda,
              DecodedEvent *out, int maxEvents)
{
    if (!scl || !sda || !out || n < 4 || !(dt > 0.0) || maxEvents <= 0)
        return 0;
    int count = 0;
    bool inFrame = false;
    bool firstByte = false;
    int bits = 0, value = 0;
    double byteStart = 0.0;
    bool pScl = scl[0] >= thrScl, pSda = sda[0] >= thrSda;
    for (int i = 1; i < n; ++i) {
        const bool cScl = scl[i] >= thrScl, cSda = sda[i] >= thrSda;
        const double t = double(i) * dt;
        if (pScl && cScl && pSda != cSda) {
            DecodedEvent e;
            e.tStart = e.tEnd = edgeAt(sda, i, thrSda, dt);
            e.value = -1;
            if (!cSda) { // SDA falls while SCL is high: START
                e.kind = inFrame ? EvI2cRepeatedStart : EvI2cStart;
                inFrame = true;
                firstByte = true;
                bits = value = 0;
            } else { // SDA rises while SCL is high: STOP
                e.kind = EvI2cStop;
                inFrame = false;
                bits = value = 0;
            }
            if (!push(out, count, maxEvents, e))
                return count;
        } else if (inFrame && !pScl && cScl) { // SCL rising: sample SDA
            const double te = edgeAt(scl, i, thrScl, dt);
            if (bits == 0)
                byteStart = te;
            if (bits < 8) {
                value = (value << 1) | (cSda ? 1 : 0);
                ++bits;
            } else { // ninth bit: ACK (low) or NACK (high)
                DecodedEvent e;
                e.tStart = byteStart;
                e.tEnd = te;
                if (firstByte) {
                    e.kind = EvI2cAddress;
                    e.value = value >> 1;
                    e.flags = (value & 1) ? FlagReadBit : 0;
                    firstByte = false;
                } else {
                    e.kind = EvData;
                    e.value = value;
                }
                if (cSda)
                    e.flags |= FlagNack;
                if (!push(out, count, maxEvents, e))
                    return count;
                bits = value = 0;
            }
        }
        (void)t;
        pScl = cScl;
        pSda = cSda;
    }
    return count;
}

int decodeSpi(const float *sck, const float *data, int n, double dt, float thrSck, float thrData,
              const SpiConfig &cfg, DecodedEvent *out, int maxEvents)
{
    if (!sck || !data || !out || n < 4 || !(dt > 0.0) || maxEvents <= 0)
        return 0;
    const int wordBits = std::clamp(cfg.bits, 4, 32);
    const bool sampleOnRising = cfg.cpol == cfg.cpha;
    int count = 0;
    int bits = 0;
    long long value = 0;
    double wordStart = 0.0, lastEdge = -1.0, lastInterval = 0.0;
    bool prev = sck[0] >= thrSck;
    for (int i = 1; i < n; ++i) {
        const bool cur = sck[i] >= thrSck;
        if (cur == prev)
            continue;
        prev = cur;
        if (cur != sampleOnRising)
            continue;
        const double te = edgeAt(sck, i, thrSck, dt);
        if (lastEdge >= 0.0) {
            const double interval = te - lastEdge;
            const double gap = cfg.frameGap > 0.0 ? cfg.frameGap : 4.0 * lastInterval;
            if (bits > 0 && lastInterval > 0.0 && interval > gap) {
                bits = 0; // an idle clock ends the word early (chip select toggled)
                value = 0;
            } else if (bits > 0) {
                lastInterval = interval;
            }
        }
        lastEdge = te;
        const int bit = data[i] >= thrData ? 1 : 0;
        if (bits == 0)
            wordStart = te;
        if (cfg.msbFirst)
            value = (value << 1) | bit;
        else
            value |= (long long)bit << bits;
        if (++bits == wordBits) {
            DecodedEvent e;
            e.tStart = wordStart;
            e.tEnd = te + 0.5 * lastInterval;
            e.value = int32_t(value & 0xFFFFFFFFLL);
            e.kind = EvData;
            if (!push(out, count, maxEvents, e))
                return count;
            bits = 0;
            value = 0;
        }
    }
    return count;
}

} // namespace openosc::dsp
