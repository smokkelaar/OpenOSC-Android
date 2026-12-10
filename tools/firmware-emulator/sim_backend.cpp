// SPDX-License-Identifier: GPL-3.0-or-later
// Links the OpenOSC firmware (GPL-3.0), so this tool is GPL-3.0 too; the app does not contain it.
#include "sim_backend.hpp"
#include "openosc/acquisition/arena.hpp"
#include "openosc/acquisition/ranges.hpp"
#include "openosc/acquisition/record_depths.hpp"
#include "openosc/acquisition/timebases.hpp"
#include "openosc/board/current.hpp"
#include "openosc/measurement/dmm/packet.hpp"
#include "openosc/measurement/dmm/result.hpp"
#include "openosc/screenshot/bmp.hpp"
#include "openosc/settings/setting_paths.hpp"
#include <algorithm>
#include <cerrno>
#include <dirent.h>
#include <strings.h>
#include <sys/stat.h>
#include <unistd.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <sstream>

#ifndef OPENOSC_VERSION
#define OPENOSC_VERSION "emulator"
#endif

namespace emu {
namespace {
// The board the engine was built for (OPENOSC_BOARD): the ZT706S plays its generator on a serial module.
constexpr bool ModuleGenerator = board::Current::Features.generator == board::GeneratorDriver::SerialModule;
} // namespace

namespace {
constexpr double Pi = 3.14159265358979323846;
// The ADC's own noise, in codes (rms), on top of what the signal carries.
constexpr double AdcNoiseCodes = 0.35;
// CalibrationData::transfer without a factory record (NominalGain 1.20): 20 lines a division,
// Y = 80 - .625 * gain * code.
constexpr double NominalGain = 1.20;
double voltsPerCode(uint32_t millivolts) { return millivolts / 1000.0 * .625 * NominalGain / 20; }
double zeroCode(int position) { return (80 - position) / (.625 * NominalGain); }
double fraction(double x) { return x - std::floor(x); }
// The firmware's Auto wait (CaptureDma::autoWaitMs): the record's duration within 20 ms..1 s.
double autoWaitSeconds(uint32_t samples, double rate) { return std::clamp(samples / rate, 0.020, 1.0); }
}

double Signal::clean(double t, double generator) const {
    const double p = periodic() ? fraction(t * hertz) : 0;
    switch (shape) {
    case Shape::Off: return 0;
    case Shape::Dc: return offset;
    case Shape::Sine: return offset + amplitude * std::sin(2 * Pi * p);
    case Shape::Square: return offset + (p < duty ? amplitude : -amplitude);
    case Shape::Triangle: return offset + amplitude * (p < .5 ? 4 * p - 1 : 3 - 4 * p);
    case Shape::Sawtooth: return offset + amplitude * (2 * p - 1);
    case Shape::Pulse: return offset + (p < duty ? amplitude : 0);
    case Shape::Generator: return generator;
    }
    return 0;
}

std::complex<double> Signal::response(double hz) const {
    using C = std::complex<double>;
    const double x = corner > 0 ? hz / corner : 0;
    const C jx(0, x), jq(0, q > 0 ? x / q : 0);
    C h(1, 0);
    switch (filter) {
    case Filter::None: break;
    case Filter::LowPass: h = 1.0 / (1.0 + jx); break;
    case Filter::HighPass: h = jx / (1.0 + jx); break;
    case Filter::LowPass2: h = 1.0 / (1.0 - x * x + jq); break;
    case Filter::BandPass: h = jq / (1.0 - x * x + jq); break;
    case Filter::Notch: h = (1.0 - x * x) / (1.0 - x * x + jq); break;
    }
    return gain * h;
}

bool Signal::parse(const std::string &text, Signal &out, std::string &error) {
    // "<shape> [hertz] [amplitude] [offset] [duty] [noise]": OFF, DC <volts>, GEN, or a periodic shape.
    std::istringstream in(text);
    std::string word;
    in >> word;
    for (auto &c : word) c = char(std::toupper(uint8_t(c)));
    Signal s = out;
    if (word == "OFF") s.shape = Shape::Off;
    else if (word == "DC") { s.shape = Shape::Dc; if (!(in >> s.offset)) { error = "DC needs volts"; return false; } in >> s.noise; out = s; return true; }
    else if (word == "GEN") {
        // "GEN [LP|HP|LP2|BP|NOTCH <corner Hz> [q] [gain]]": the generator through a device under test.
        s.shape = Shape::Generator;
        s.filter = Filter::None; s.gain = 1;
        std::string kind;
        if (in >> kind) {
            for (auto &c : kind) c = char(std::toupper(uint8_t(c)));
            if (kind == "LP") s.filter = Filter::LowPass;
            else if (kind == "HP") s.filter = Filter::HighPass;
            else if (kind == "LP2") s.filter = Filter::LowPass2;
            else if (kind == "BP") s.filter = Filter::BandPass;
            else if (kind == "NOTCH" || kind == "BS") s.filter = Filter::Notch;
            else { error = "unknown filter " + kind + " (LP, HP, LP2, BP, NOTCH)"; return false; }
            if (!(in >> s.corner) || !(s.corner > 0)) { error = "the filter needs its corner frequency in Hz"; return false; }
            double v;
            if (in >> v) s.q = v;
            if (in >> v) s.gain = v;
            if (!(s.q > 0) || !(s.gain > 0)) { error = "q and gain must be positive"; return false; }
        }
    }
    else if (word == "SINE") s.shape = Shape::Sine;
    else if (word == "SQUARE") s.shape = Shape::Square;
    else if (word == "TRIANGLE") s.shape = Shape::Triangle;
    else if (word == "SAW" || word == "SAWTOOTH") s.shape = Shape::Sawtooth;
    else if (word == "PULSE") s.shape = Shape::Pulse;
    else { error = "unknown shape " + word; return false; }
    if (s.shape != Shape::Off && s.shape != Shape::Generator) {
        double v;
        if (in >> v) s.hertz = v;
        if (in >> v) s.amplitude = v;
        if (in >> v) s.offset = v;
        if (in >> v) s.duty = std::clamp(v, 0.0, 1.0);
        if (in >> v) s.noise = std::max(0.0, v);
        if (!(s.hertz > 0)) { error = "frequency must be positive"; return false; }
    }
    out = s;
    return true;
}

std::string Signal::describe() const {
    static constexpr const char *names[] = {"OFF", "DC", "SINE", "SQUARE", "TRIANGLE", "SAW", "PULSE", "GEN"};
    char text[128];
    static constexpr const char *filters[] = {"", "LP", "HP", "LP2", "BP", "NOTCH"};
    if (shape == Shape::Dc) std::snprintf(text, sizeof text, "DC %g V noise %g", offset, noise);
    else if (shape == Shape::Generator && filter != Filter::None)
        std::snprintf(text, sizeof text, "GEN %s %g Hz q %g gain %g", filters[unsigned(filter)], corner, q, gain);
    else if (shape == Shape::Off || shape == Shape::Generator) std::snprintf(text, sizeof text, "%s", names[unsigned(shape)]);
    else std::snprintf(text, sizeof text, "%s %g Hz amp %g V offset %g V duty %g noise %g", names[unsigned(shape)], hertz, amplitude, offset, duty, noise);
    return text;
}

// SimBackend::SimBackend is in sim_bode.cpp, where the Bode session's type is complete.

void SimBackend::restart() {
    mode_ = MeasurementMode::Oscilloscope;
    parallel_ = parallelProfile_ = remote_ = false;
    request_ = ScopeRequest{};
    request_.trigger.reject = true; // ScopePreferences::triggerReject's default.
    inputs_[0] = Signal{};
    inputs_[1] = Signal{Signal::Shape::Pulse, 1000, 3.3, 0, 0.5, 0.01};
    held_ = singleDone_ = forced_ = false;
    sequence_ = publishedSequence_ = 0;
    published_ = Record{}; lease_ = Record{}; leaseValid_ = freshFrame_ = false;
    previousSequence_ = 0; previousTime_ = 0;
    function_ = targetFunction_ = dmm::Function::VoltageDc;
    autoRange_ = targetAuto_ = true; meterHeld_ = relative_ = false; relativeOffset_ = 0; rangeIndex_ = 0;
    reading_ = dmm::Result{}; packetValid_ = false; meterSequence_ = 0;
    operation_ = MeterOp::None; operationStatus_ = DataStatus::Ok;
    stats_ = Stats{};
    generator_ = generator::Snapshot{};
    generator_.requested = generator::Settings{};
    // The ZT703S's DAC timer at the remote's 200 MHz profile; 0 on the ZT706S (its module has no DAC).
    generator_.timerHz = ModuleGenerator ? 0 : 200000000;
    if (!ModuleGenerator) generator::OutputPlan::calculate(generator_.requested, generator_.timerHz, generator_.applied);
    generator_.status = DataStatus::Ok;
    generatorChanged();
    bodeForget();
    configValid_ = plan(request_, config_);
    arm(nowMs_);
}

// The capture plan of DataAccess::samplePlan at the remote's 200 MHz profile: 100 MSa/s a channel
// (TIM1 at the core clock, ADC divider 2), half while the generator's DMA loads the bus.
bool SimBackend::plan(const ScopeRequest &r, scope::FrameMetadata &m) const {
    const bool rolling = r.rolling();
    const unsigned channels = r.channels();
    if (!channels) return false;
    const uint32_t maximumRate = generator_.enabled && !generator_.applied.pwm ? 50000000 : 100000000;
    const uint32_t capacity = rolling ? scope::AcquisitionArena::RollWindow : scope::RecordBudget::Maximum / channels;
    const uint32_t depth = rolling ? std::min<uint32_t>(r.depth(), scope::AcquisitionArena::RollWindow) : std::min<uint32_t>(r.depth(), capacity & ~3u);
    scope::SamplePlan p;
    if (!scope::SamplePlan::calculate(r.timebaseNs, depth, maximumRate, capacity, p, scope::SamplePlan::FullSpeedHeadroom, 1,
                                      rolling ? 0 : r.windowPoints(), rolling ? 0 : r.trigger.videoSearchMs(),
                                      scope::RecordBudget::perChannel(scope::RecordBudget::Default, channels))) return false;
    m = scope::FrameMetadata{};
    m.timebaseNs = r.timebaseNs;
    m.samplesPerSecond = p.rate;
    m.samples = m.ring = p.count;
    m.layout = scope::Layout::Linear;
    m.timingVerified = true;
    m.rolling = rolling;
    m.budgetK = uint16_t(rolling ? 0 : r.recordPoints / 1024);
    if (!rolling) { m.pretrigger = uint32_t((uint64_t(m.samples) - 1) * r.trigger.position / 1000); m.pretriggerKnown = true; }
    for (unsigned c = 0; c < 2; ++c) {
        auto &ch = m.channels[c];
        ch.millivoltsPerDivision = scope::VoltageRanges::millivolts(r.frontend.range[c]);
        ch.probeNumerator = r.probeNumerator[c]; ch.probeDenominator = r.probeDenominator[c];
        ch.voltsPerCode = voltsPerCode(ch.millivoltsPerDivision);
        ch.zeroCode = zeroCode(r.frontend.position[c]);
        ch.coupling = r.frontend.coupling[c];
        ch.analogPosition = int16_t(r.frontend.position[c]);
        ch.enabled = r.frontend.enabled[c];
        ch.calibrated = true;
    }
    return m.valid();
}

bool SimBackend::configureScope(const ScopeRequest &r) { return !bodeOwns() && applyScope(r); }

bool SimBackend::applyScope(const ScopeRequest &r) {
    if (!scopeServed()) return false;
    scope::FrameMetadata m;
    for (unsigned c = 0; c < 2; ++c)
        if (r.frontend.range[c] >= scope::VoltageRanges::Count || r.frontend.position[c] < 0 || r.frontend.position[c] > 160) return false;
    if (!r.trigger.valid() || !plan(r, m)) return false;
    request_ = r;
    config_ = m; configValid_ = true;
    // A new setting restarts the capture (a held record stays held: StageIfHeld, until RUN).
    if (!held_) arm(nowMs_);
    return true;
}

bool SimBackend::run(bool single) {
    if (!scopeServed() || bodeOwns()) return false;
    if (single) {
        auto r = request_; r.trigger.mode = scope::TriggerMode::Single;
        if (!plan(r, config_)) return false;
        request_ = r;
    }
    held_ = false; singleDone_ = false;
    arm(nowMs_);
    return true;
}

void SimBackend::stop() {
    if (bodeOwns()) return; // The sweep's capture: STOP leaves it running.
    held_ = true; capture_ = Capture::Idle;
}

bool SimBackend::waiting() const {
    return scopeServed() && !held_ && capture_ == Capture::Armed && request_.trigger.mode != scope::TriggerMode::Auto;
}

// DataAccess::forceScope: refused while held; rolling takes it without a record of its own; otherwise
// the capture in progress (or the next one to start) ends now.
bool SimBackend::forceTrigger() {
    if (!scopeServed() || held_ || !configValid_ || autoBusy_ || bodeOwns()) return false;
    if (capture_ == Capture::Rolling) return true;
    forced_ = true;
    return true;
}

void SimBackend::arm(uint32_t nowMs) {
    if (!configValid_) { capture_ = Capture::Idle; return; }
    armedAt_ = seconds(nowMs);
    armedAfter_ = sequence_; // DataAccess::beforeArm: older records are not served while running.
    if (config_.rolling) {
        capture_ = Capture::Rolling;
        rollStart_ = armedAt_; rollRate_ = config_.samplesPerSecond.value(); rollPoints_ = 0; rollPublishedAt_ = nowMs;
        return;
    }
    capture_ = Capture::Armed;
    readyAt_ = armedAt_;
    armedTrigger_ = false;
}

double SimBackend::generatorVolts(double t) const {
    if (!generator_.enabled) return 0;
    const auto &s = generator_.requested;
    double low, high;
    if (ModuleGenerator) { // Nominal: the amplitude peak to peak around 0 V (the module's real levels are not established).
        low = -s.amplitudeMillivolts / 2000.0; high = -low;
    } else {
        const auto codes = generator::Levels::codes(s);
        low = codes.minimum * 3.3 / 4095; high = codes.maximum * 3.3 / 4095;
    }
    const double hz = generatorHz();
    const double p = fraction(t * hz), mid = (low + high) / 2, half = (high - low) / 2, duty = s.dutyPermille / 1000.0;
    switch (s.shape) {
    case generator::Shape::Sine: return mid + half * std::sin(2 * Pi * p);
    case generator::Shape::Square: return p < duty ? high : low;
    case generator::Shape::Triangle: return mid + half * (p < .5 ? 4 * p - 1 : 3 - 4 * p);
    case generator::Shape::HalfSine: return low + (high - low) * std::max(0.0, std::sin(2 * Pi * p));
    case generator::Shape::PositiveSine: return low + (high - low) * std::fabs(std::sin(2 * Pi * p));
    case generator::Shape::Sawtooth: return low + (high - low) * p;
    default: return mid;
    }
}

double SimBackend::generatorHz() const {
    const double actual = generator_.applied.actualHz.value();
    return actual > 0 ? actual : generator_.requested.frequencyHz.value();
}

void SimBackend::generatorChanged() {
    constexpr unsigned Steps = 1024;
    const double hz = generatorHz();
    double sum = 0;
    if (generator_.enabled && hz > 0)
        for (unsigned i = 0; i < Steps; ++i) sum += generatorVolts((i + .5) / Steps / hz);
    generatorMean_ = sum / Steps;
}

// A Generator input through its DUT: the mean at H(0), the rest at H(f) of the fundamental, as a
// gain and a time shift (the phase).
double SimBackend::source(unsigned c, double t) const {
    const auto &s = inputs_[c];
    if (s.shape != Signal::Shape::Generator) return s.clean(t, 0);
    if (s.filter == Signal::Filter::None) return generatorVolts(t);
    const double hz = generatorHz();
    if (!generator_.enabled || !(hz > 0)) return 0;
    const auto h = s.response(hz);
    const double shift = std::arg(h) / (2 * Pi * hz);
    return generatorMean_ * s.response(0).real() + std::abs(h) * (generatorVolts(t + shift) - generatorMean_);
}

// The front end: the tip's volts as the ADC sees them (AC coupling removes the mean of a periodic input).
double SimBackend::analog(unsigned c, double t) {
    const auto &s = inputs_[c];
    double v = source(c, t);
    if (request_.frontend.coupling[c] == scope::Coupling::Ac) {
        if (s.shape == Signal::Shape::Dc) v = 0;
        else if (s.shape == Signal::Shape::Generator) v -= generatorMean_ * s.response(0).real();
        else if (s.periodic()) {
            const double mean = s.shape == Signal::Shape::Pulse ? s.offset + s.amplitude * s.duty
                              : s.shape == Signal::Shape::Square ? s.offset + s.amplitude * (2 * s.duty - 1) : s.offset;
            v -= mean;
        }
    }
    return v + s.noise * gauss_(random_);
}

// The next trigger crossing at or after `from` (seconds): the noise-free trigger input's crossing of
// the level, found within one period and repeated every period. False: the input never crosses it.
bool SimBackend::findTrigger(double from, double &crossing) const {
    const unsigned c = unsigned(request_.trigger.channel) & 1;
    const auto &s = inputs_[c];
    double period = s.period();
    if (s.shape == Signal::Shape::Generator && generator_.enabled) period = 1.0 / generator_.requested.frequencyHz.value();
    if (!(period > 0) || !request_.frontend.enabled[c]) return false;
    const auto &ch = config_.channels[c];
    const double scale = ch.voltsPerCode * ch.probeNumerator / ch.probeDenominator;
    const double level = request_.trigger.level;
    const bool rising = request_.trigger.edge == scope::Edge::Rising;
    const bool ac = request_.frontend.coupling[c] == scope::Coupling::Ac;
    constexpr unsigned Steps = 4096;
    double codes[Steps], mean = 0;
    for (unsigned i = 0; i < Steps; ++i) { codes[i] = source(c, i * period / Steps); mean += codes[i]; }
    mean /= Steps;
    double low = 1e9, high = -1e9;
    for (auto &v : codes) {
        v = ch.zeroCode + ((ac ? v - mean : v) / scale);
        v = std::clamp(v, -128.0, 127.0);
        low = std::min(low, v); high = std::max(high, v);
    }
    const double reject = request_.trigger.reject ? scope::TriggerSettings::RejectCodes : 0;
    if (rising ? !(low < level - reject && high >= level) : !(high > level + reject && low <= level)) return false;
    double phase = -1;
    for (unsigned i = 0; i < Steps && phase < 0; ++i) {
        const double a = codes[(i + Steps - 1) % Steps], b = codes[i];
        if (rising ? (a < level && b >= level) : (a > level && b <= level))
            phase = (i - 1 + (b == a ? 1 : (level - a) / (b - a))) * period / Steps;
    }
    if (phase < 0) return false;
    crossing = phase + period * std::ceil((from - phase) / period);
    return true;
}

void SimBackend::fill(Record &record, double start, uint32_t samples, uint32_t first) {
    const auto &m = record.metadata;
    const double rate = m.samplesPerSecond.value();
    record.words.resize(m.ring);
    int16_t last[2] = {0, 0};
    for (uint32_t i = 0; i < samples; ++i) {
        const double t = start + (first + i) / rate;
        uint16_t word = 0;
        for (unsigned c = 0; c < 2; ++c) {
            if (!m.channels[c].enabled) continue;
            const auto &ch = m.channels[c];
            const double scale = ch.voltsPerCode * ch.probeNumerator / ch.probeDenominator;
            double code = ch.zeroCode + analog(c, t) / scale + AdcNoiseCodes * gauss_(random_);
            int value = int(std::lround(std::clamp(code, -128.0, 127.0)));
            last[c] = int16_t(value);
            word |= uint16_t(uint8_t(int8_t(value))) << (8 * c);
        }
        record.words[first + i] = word;
    }
    (void)last;
}

void SimBackend::publish(Record &record, double startSeconds) {
    record.metadata.sequence = ++sequence_;
    record.metadata.timestampUs = uint64_t(std::llround(std::max(0.0, startSeconds) * 1e6));
    record.valid = true;
    published_ = record;
    publishedSequence_ = record.metadata.sequence;
    if (options_.trace)
        std::fprintf(stderr, "[scope] frame %u: %u points at %.6g Sa/s%s%s\n", unsigned(publishedSequence_), unsigned(record.metadata.samples),
                     record.metadata.samplesPerSecond.value(), record.metadata.triggered ? ", triggered" : "", record.metadata.rolling ? ", roll" : "");
}

void SimBackend::captureTick(uint32_t nowMs) {
    const double now = seconds(nowMs);
    if (now < readyAt_) return;
    const auto &m = config_;
    const double rate = m.samplesPerSecond.value();
    const uint32_t n = m.samples, pre = m.pretrigger;
    double crossing = 0;
    const bool edge = !forced_ && findTrigger(readyAt_ + pre / rate, crossing);
    double start = 0;
    bool triggered = false;
    if (edge && crossing - readyAt_ <= (request_.trigger.mode == scope::TriggerMode::Auto ? autoWaitSeconds(n, rate) + pre / rate : 1e30)) {
        // The sample clock runs free: the trigger point is the first sample at or after the crossing.
        const double k = std::ceil(crossing * rate);
        start = (k - pre) / rate;
        triggered = true;
    } else if (forced_ || request_.trigger.mode == scope::TriggerMode::Auto) {
        start = forced_ ? std::max(readyAt_, now - n / rate) : readyAt_ + autoWaitSeconds(n, rate);
        start = std::floor(start * rate) / rate;
    } else return; // Normal or Single: no edge, keep waiting.
    if (now < start + n / rate) return; // The record is still being captured.
    building_.metadata = m;
    building_.metadata.forced = forced_ && !triggered;
    if (triggered) { building_.metadata.triggered = true; building_.metadata.triggerIndex = pre; building_.metadata.triggerEdge = {request_.trigger.level, request_.trigger.channel, request_.trigger.edge == scope::Edge::Rising, true}; }
    fill(building_, start, n);
    publish(building_, start);
    forced_ = false;
    if (request_.trigger.mode == scope::TriggerMode::Single) { held_ = true; singleDone_ = true; capture_ = Capture::Idle; return; }
    readyAt_ = now + (options_.frameOverheadMs + options_.frameOverheadPerPointUs * n / 1000.0) / 1000.0;
}

// Roll (ACQ:ROLL, >= 200 ms/div in Auto): the newest points scroll in; a record grows to the depth.
void SimBackend::rollTick(uint32_t nowMs) {
    if (uint32_t(nowMs - rollPublishedAt_) < 100) return;
    rollPublishedAt_ = nowMs;
    const double now = seconds(nowMs);
    const uint64_t total = uint64_t((now - rollStart_) * rollRate_);
    const uint32_t depth = config_.samples;
    const uint32_t samples = uint32_t(std::min<uint64_t>(total, depth));
    if (samples < 4) return;
    building_.metadata = config_;
    building_.metadata.samples = building_.metadata.ring = samples;
    building_.metadata.rollPhase = total - samples;
    building_.metadata.pretriggerKnown = false;
    const double first = rollStart_ + double(total - samples) / rollRate_;
    fill(building_, first, samples);
    publish(building_, first);
}

bool SimBackend::autoScale() {
    if (!scopeServed() || operation_ != MeterOp::None || bodeOwns()) return false;
    // AutoSetup (about 1.5 s on the instrument): V/div for about 6 divisions, a time base with about
    // two periods on screen, the trigger at the middle of the trigger channel's swing.
    auto r = request_;
    for (unsigned c = 0; c < 2; ++c) {
        if (!r.frontend.enabled[c]) continue;
        double low = 1e9, high = -1e9;
        for (unsigned i = 0; i < 2000; ++i) {
            const double t = i / 2000.0 / std::max(1.0, inputs_[c].hertz);
            const double v = source(c, t) * r.probeDenominator[c] / r.probeNumerator[c];
            low = std::min(low, v); high = std::max(high, v);
        }
        const double span = std::max(high - low, 0.02);
        unsigned range = scope::VoltageRanges::Count - 1;
        for (unsigned i = 0; i < scope::VoltageRanges::Count; ++i)
            if (scope::VoltageRanges::millivolts(i) / 1000.0 * 6 >= span) { range = i; break; }
        r.frontend.range[c] = range;
        const double centre = r.frontend.coupling[c] == scope::Coupling::Ac ? 0 : (low + high) / 2;
        const double lines = centre / (scope::VoltageRanges::millivolts(range) / 1000.0) * 20;
        r.frontend.position[c] = std::clamp(int(std::lround(80 - lines)), 0, 160);
    }
    const unsigned t = unsigned(r.trigger.channel) & 1;
    if (inputs_[t].periodic()) r.timebaseNs = scope::Timebases::nearest(2.0 / inputs_[t].hertz / 10 * 1e9);
    r.trigger.level = 0;
    r.trigger.mode = scope::TriggerMode::Auto;
    held_ = false;
    if (!configureScope(r)) return false;
    // The trigger level as a code at the swing's middle.
    double crossing;
    if (!findTrigger(0, crossing)) {
        const auto &ch = config_.channels[t];
        const double v = source(t, 0);
        request_.trigger.level = int16_t(std::clamp(std::lround(ch.zeroCode + v / (ch.voltsPerCode * ch.probeNumerator / ch.probeDenominator)), -120L, 120L));
    }
    operation_ = MeterOp::None;
    operationDoneMs_ = nowMs_ + 1500;
    autoBusy_ = true;
    return true;
}

const scope::FrameView *SimBackend::frame(bool refresh) {
    if (refresh) releaseFrame();
    if (bodeOwns()) { releaseFrame(); return nullptr; } // Not a sweep's record: its lease would hold the capture.
    if (!scopeServed()) return nullptr;
    if (!leaseValid_) {
        // acquireScope: the newest record; while running only one captured since the last arm,
        // while held the newest whatever settings it had (STOP before a new capture holds the old one).
        if (!published_.valid || (!held_ && published_.metadata.sequence <= armedAfter_)) return nullptr;
        lease_ = published_;
        leaseValid_ = true;
        const uint16_t *banks[4] = {lease_.words.data(), nullptr, nullptr, nullptr};
        leaseView_ = scope::FrameView(lease_.metadata, banks, lease_.words.size());
    }
    const auto &m = lease_.metadata;
    if (freshFrame_ && !held_ && m.sequence == previousSequence_ && m.timestampUs == previousTime_) {
        leaseValid_ = false; return nullptr; // Not newer than the record this host read last.
    }
    freshFrame_ = false;
    return leaseView_.valid() ? &leaseView_ : nullptr;
}

void SimBackend::releaseFrame() {
    if (leaseValid_) {
        previousSequence_ = lease_.metadata.sequence;
        previousTime_ = lease_.metadata.timestampUs;
        freshFrame_ = true;
    }
    leaseValid_ = false;
}

bool SimBackend::counter(unsigned channel, scope::CounterReading &reading) const {
    // The hardware counter counts the comparator's edges at the trigger level.
    if (channel > 1 || !scopeServed()) return false;
    double crossing;
    auto self = const_cast<SimBackend *>(this);
    const auto saved = self->request_.trigger.channel;
    self->request_.trigger.channel = scope::Channel(channel);
    const bool edges = findTrigger(0, crossing);
    self->request_.trigger.channel = saved;
    if (!edges) return false;
    const auto &s = inputs_[channel];
    reading = scope::CounterReading{};
    reading.hertz = s.shape == Signal::Shape::Generator ? generator_.requested.frequencyHz.value() : s.hertz;
    reading.valid = true;
    reading.gateUs = 100000;
    reading.edges = uint32_t(reading.hertz / 10);
    reading.endMs = nowMs_; reading.startMs = nowMs_ - 100;
    return true;
}

scope::CaptureProgress SimBackend::captureProgress() const {
    scope::CaptureProgress p;
    if (!scopeServed()) return p;
    p.active = capture_ == Capture::Rolling;
    p.sequence = publishedSequence_;
    p.words = capture_ == Capture::Rolling ? uint64_t((seconds(nowMs_) - rollStart_) * rollRate_) : 0;
    p.status = DataStatus::Ok;
    return p;
}

bool SimBackend::parallel(bool enabled) {
    if (enabled && !parallel_) parallelProfile_ = mode_ == MeasurementMode::Multimeter;
    parallel_ = enabled;
    return true;
}

bool SimBackend::screen(MeasurementMode mode) {
    if (unsigned(mode) >= unsigned(MeasurementMode::Count)) return false;
    if (mode == mode_) return true;
    if (bode_ && !bodeRestore()) return false; // A mode change closes Bode once its originals are back.
    bodeClose();
    mode_ = mode;
    if (scopeServed() && !held_) arm(nowMs_);
    return true;
}

scpi::InstrumentFeatures SimBackend::instrumentFeatures() const { return {board::Current::Name, board::Current::Features}; }
const char *SimBackend::version() const { return OPENOSC_VERSION; }

// ---- Generator ---------------------------------------------------------------------------------
bool SimBackend::configureGenerator(const generator::Settings &settings) { return !bodeOwns() && applyGenerator(settings); }
bool SimBackend::output(bool enabled) { return !bodeOwns() && applyOutput(enabled); }

bool SimBackend::applyGenerator(const generator::Settings &settings) {
    if (!settings.valid()) return false;
    generator::OutputPlan applied;
    // The ZT706S module: the engine already checked the setting with ModuleCapabilities::accepts.
    if (!ModuleGenerator && !generator::OutputPlan::calculate(settings, generator_.timerHz, applied)) return false;
    // The module plays what it was asked (nominal: its own clock's rounding is not modelled).
    if (ModuleGenerator) applied.actualHz = {settings.frequencyHz.numerator, settings.frequencyHz.denominator};
    generator_.requested = settings; generator_.applied = applied;
    generator_.status = DataStatus::Busy; generatorSettleMs_ = nowMs_ + 120;
    generatorChanged();
    if (configValid_) plan(request_, config_);
    return true;
}
bool SimBackend::applyOutput(bool enabled) {
    generator_.enabled = enabled;
    generator_.status = DataStatus::Busy; generatorSettleMs_ = nowMs_ + 60;
    generatorChanged();
    if (configValid_) plan(request_, config_); // The DAC's DMA halves the capture rate.
    return true;
}

// ---- DMM ---------------------------------------------------------------------------------------
namespace {
struct Display { const char *unit; double factor; };
Display displayUnit(const char *unit) {
    static constexpr Display units[] = {{"V", 1}, {"mV", 1e3}, {"A", 1}, {"mA", 1e3}, {"Ohm", 1}, {"kOhm", 1e-3},
                                        {"MOhm", 1e-6}, {"nF", 1e9}, {"uF", 1e6}, {"mF", 1e3}};
    for (const auto &u : units) if (!std::strcmp(u.unit, unit)) return u;
    return {"V", 1};
}
uint8_t segment(char c) {
    static constexpr uint8_t digits[] = {0xeb, 0x0a, 0xad, 0x8f, 0x4e, 0xc7, 0xe7, 0x8a, 0xef, 0xcf};
    if (c >= '0' && c <= '9') return digits[c - '0'];
    if (c == 'L') return 0x61;
    if (c == '-') return 0x24;
    return 0;
}
bool acFunction(dmm::Function f) {
    return f == dmm::Function::VoltageAc || f == dmm::Function::CurrentAc || f == dmm::Function::MillivoltsAc || f == dmm::Function::MilliampsAc;
}
unsigned keyGroup(dmm::Function f) { return unsigned(dmm::Functions::group(f)); }
}

double SimBackend::meterValue(dmm::Function f, bool &overload) {
    const auto &in = meterInputs_;
    overload = false;
    double v = 0;
    switch (f) {
    case dmm::Function::VoltageDc: v = in.voltsDc; break;
    case dmm::Function::VoltageAc: v = in.voltsAc; break;
    case dmm::Function::MillivoltsDc: v = in.voltsDc; break;
    case dmm::Function::MillivoltsAc: v = in.voltsAc; break;
    case dmm::Function::CurrentDc: case dmm::Function::MilliampsDc: v = in.ampsDc; break;
    case dmm::Function::CurrentAc: case dmm::Function::MilliampsAc: v = in.ampsAc; break;
    case dmm::Function::Resistance: case dmm::Function::Continuity: v = in.ohms; overload = in.open; break;
    case dmm::Function::Diode: v = in.diodeVolts; overload = in.open; break;
    case dmm::Function::Capacitance: v = in.farads; break;
    default: break;
    }
    return v * (1 + in.noise * gauss_(random_));
}

// One controller packet (dmm::Decoder's layout): five digits p[4]..p[0], the point as bit 4 of the
// digit after it, the sign as bit 4 of p[4]; flags in p[9], p[10], p[14], p[15].
void SimBackend::buildPacket(double si, bool overload, bool blank) {
    uint8_t bytes[18]{0xff};
    auto *p = bytes + 1;
    const auto f = operation_ == MeterOp::Function ? targetFunction_ : function_;
    unsigned count = 0;
    const auto *ranges = dmm::Ranges::list(f, count);
    const char *unit = "V";
    unsigned decimals = 4, index = operation_ == MeterOp::Function ? 0 : rangeIndex_;
    if (ranges && count) {
        if (autoRange_ && operation_ != MeterOp::Range) {
            index = count - 1;
            for (unsigned i = 0; i < count; ++i) if (std::fabs(si) < ranges[i].maximumSi) { index = i; break; }
            if (operation_ != MeterOp::Function) rangeIndex_ = index;
        }
        index = std::min(index, count - 1);
        unit = ranges[index].unit; decimals = ranges[index].decimals;
        if (std::fabs(si) >= ranges[index].maximumSi) overload = true;
    } else if (f == dmm::Function::Continuity) { unit = "Ohm"; decimals = 1; if (si >= 250) overload = true; }
    else if (f == dmm::Function::Diode) { unit = "V"; decimals = 4; if (si >= 2.5) overload = true; }
    const auto display = displayUnit(unit);
    char digits[6] = "     ";
    if (blank) std::memcpy(digits, "-----", 5);
    else if (overload) std::memcpy(digits, " 0L  ", 5);
    else {
        const long scaled = std::lround(std::fabs(si) * display.factor * std::pow(10.0, decimals));
        char text[16];
        std::snprintf(text, sizeof text, "%05ld", std::min(scaled, 99999L));
        std::memcpy(digits, text, 5);
        for (unsigned i = 0; i + 1 < 5 - decimals && digits[i] == '0'; ++i) digits[i] = ' '; // Leading zeros blank.
    }
    for (unsigned i = 0; i < 5; ++i) p[4 - i] = segment(digits[i]);
    if (decimals >= 1 && decimals <= 4) p[decimals - 1] |= 0x10;
    if (!blank && !overload && si < 0) p[4] |= 0x10;
    // Function flags.
    switch (f) {
    case dmm::Function::VoltageDc: case dmm::Function::MillivoltsDc: case dmm::Function::CurrentDc: case dmm::Function::MilliampsDc:
        p[10] |= 0x10; break;
    case dmm::Function::VoltageAc: case dmm::Function::MillivoltsAc: case dmm::Function::CurrentAc: case dmm::Function::MilliampsAc:
        p[10] |= 0x40; break;
    case dmm::Function::Continuity: p[9] |= 0x40; break;
    case dmm::Function::Diode: p[9] |= 0x80; break;
    default: break;
    }
    if (!std::strcmp(unit, "V")) p[15] |= 2;
    else if (!std::strcmp(unit, "mV")) p[15] |= 2 | 8;
    else if (!std::strcmp(unit, "A")) p[15] |= 1;
    else if (!std::strcmp(unit, "mA")) p[15] |= 1 | 8;
    else if (!std::strcmp(unit, "Ohm")) p[15] |= 64;
    else if (!std::strcmp(unit, "kOhm")) p[15] |= 64 | 32;
    else if (!std::strcmp(unit, "MOhm")) p[15] |= 64 | 16;
    else if (!std::strcmp(unit, "nF")) { p[15] |= 4; p[14] |= 64; }
    else if (!std::strcmp(unit, "uF")) { p[15] |= 4; p[14] |= 128; }
    else if (!std::strcmp(unit, "mF")) { p[15] |= 4 | 8; }
    if (ranges && count) p[10] |= autoRange_ ? 0x04 : 0x08;
    if (meterHeld_) p[10] |= 0x80;
    if (relative_) p[9] |= 0x20;
    if (acFunction(f) && !blank) { // The frequency of the AC input: four digits, kHz from 1 kHz.
        const double hz = meterInputs_.hertzAc;
        const bool kilo = hz >= 1000;
        const double shown = kilo ? hz / 1000 : hz;
        const unsigned e = shown < 10 ? 3 : shown < 100 ? 2 : 1;
        char text[8];
        std::snprintf(text, sizeof text, "%04ld", std::min(std::lround(shown * std::pow(10.0, e)), 9999L));
        for (unsigned i = 0; i < 4; ++i) p[8 - i] = segment(text[i]);
        p[5 + e - 1] |= 0x10;
        if (kilo) p[9] |= 1;
    }
    bytes[17] = dmm::Packet::checksum(bytes);
    dmm::Result decoded;
    if (!dmm::Decoder::decode(bytes, sizeof bytes, decoded)) return;
    std::memcpy(packet_, bytes, sizeof bytes); packetValid_ = true;
    decoded.sequence = ++meterSequence_;
    decoded.timestampUs = uint64_t(nowMs_) * 1000;
    reading_ = decoded;
    if (reading_.primary.valid()) {
        auto &s = stats_;
        if (s.quantity != reading_.primary.quantity) s = Stats{0, 0, 0, 0, reading_.primary.quantity};
        const double v = reading_.primary.si;
        s.minimum = s.count ? std::min(s.minimum, v) : v; s.maximum = s.count ? std::max(s.maximum, v) : v;
        s.sum += v; ++s.count;
    }
}

void SimBackend::meterTick(uint32_t nowMs) {
    // An operation ends when the controller's packet shows its result (FunctionSelector and
    // RangeSelector confirm from packets): that packet is sent now, then *OPC? completes.
    bool confirm = false;
    if (operation_ != MeterOp::None && int32_t(nowMs - operationDoneMs_) >= 0 && meterServed()) {
        if (operation_ == MeterOp::Function) { function_ = targetFunction_; autoRange_ = true; rangeIndex_ = 0; relative_ = false; meterHeld_ = false; }
        else if (operation_ == MeterOp::Range) { autoRange_ = false; rangeIndex_ = targetRange_; }
        else if (operation_ == MeterOp::Auto) autoRange_ = targetAuto_;
        operation_ = MeterOp::None;
        confirm = true;
    }
    if (!meterServed() || (!confirm && int32_t(nowMs - nextPacketMs_) < 0)) return;
    nextPacketMs_ = nowMs + options_.meterPacketMs;
    if (meterHeld_ && packetValid_) { // The controller repeats the held display, with its HOLD flag.
        packet_[11] |= 0x80; packet_[17] = dmm::Packet::checksum(packet_);
        dmm::Result again;
        if (dmm::Decoder::decode(packet_, sizeof packet_, again)) { again.sequence = ++meterSequence_; again.timestampUs = uint64_t(nowMs) * 1000; reading_ = again; }
        if (confirm) finishOperation(DataStatus::Ok);
        return;
    }
    bool overload = false;
    const auto f = operation_ == MeterOp::Function ? targetFunction_ : function_;
    double v = meterValue(f, overload);
    if (relative_) v -= relativeOffset_;
    // While a function changes, the controller shows dashes of the new function until it settles.
    buildPacket(v, overload, operation_ == MeterOp::Function && int32_t(operationDoneMs_ - nowMs) > 400);
    if (confirm) finishOperation(DataStatus::Ok);
}

void SimBackend::finishOperation(DataStatus status) { operation_ = MeterOp::None; operationStatus_ = status; }

DataStatus SimBackend::meterStatus() const {
    if (!packetValid_ || !reading_.sequence) return DataStatus::NoData;
    return uint32_t(nowMs_ - uint32_t(reading_.timestampUs / 1000)) > 2000 ? DataStatus::Stale : DataStatus::Ok;
}

bool SimBackend::selectFunction(dmm::Function f) {
    if (!meterServed() || operation_ != MeterOp::None || f == dmm::Function::Temperature || f == dmm::Function::Unknown) return false;
    if (meterHeld_) return false; // functionLockedByHold.
    operationStatus_ = DataStatus::Busy;
    if (f == function_) { finishOperation(DataStatus::Ok); return true; }
    // FunctionSelector: a key press for another group, then KeySettleMs (900 ms) per press within it.
    const unsigned presses = keyGroup(f) == keyGroup(function_) ? 1 : 1 + (unsigned(f) % 3);
    operation_ = MeterOp::Function; targetFunction_ = f;
    operationDoneMs_ = nowMs_ + presses * 900 + 600;
    return true;
}

bool SimBackend::setRange(unsigned index) {
    unsigned count = 0;
    if (!meterServed() || operation_ != MeterOp::None || !dmm::Ranges::list(function_, count) || index >= count || relative_) return false;
    operationStatus_ = DataStatus::Busy;
    const unsigned steps = (index + count - rangeIndex_) % count;
    operation_ = MeterOp::Range; targetRange_ = index;
    operationDoneMs_ = nowMs_ + (autoRange_ ? 1200 : 0) + steps * 700 + 400; // RangeSelector: a press per step, SettleMs.
    return true;
}

bool SimBackend::setAuto(bool value) {
    unsigned count = 0;
    if (!meterServed() || operation_ != MeterOp::None || !dmm::Ranges::list(function_, count)) return false;
    operationStatus_ = DataStatus::Busy;
    operation_ = MeterOp::Auto; targetAuto_ = value;
    operationDoneMs_ = nowMs_ + (value ? 1950 + 300 : 1200); // AUTO: the factory's 1.95 s hold stroke.
    return true;
}

bool SimBackend::holdMeter(bool held) { if (!meterServed()) return false; meterHeld_ = held; return true; }
bool SimBackend::relativeMeter(bool enabled) {
    if (!meterServed() || !reading_.primary.valid()) return false;
    relative_ = enabled;
    relativeOffset_ = enabled ? reading_.primary.si : 0;
    return true;
}
dmm::StatisticsView SimBackend::meterStatistics() const {
    dmm::StatisticsView v;
    if (!stats_.count) return v;
    v.valid = true; v.count = stats_.count; v.minimum = stats_.minimum; v.maximum = stats_.maximum;
    v.average = stats_.sum / stats_.count; v.quantity = stats_.quantity;
    return v;
}
void SimBackend::resetMeterStatistics() { stats_ = Stats{}; }

bool SimBackend::busy() const { return operation_ != MeterOp::None || autoBusy_; }

void SimBackend::tick(uint32_t nowMs) {
    nowMs_ = nowMs;
    if (generator_.status == DataStatus::Busy && int32_t(nowMs - generatorSettleMs_) >= 0) generator_.status = DataStatus::Ok;
    if (autoBusy_ && int32_t(nowMs - operationDoneMs_) >= 0) autoBusy_ = false;
    if (scopeServed() && !held_) {
        if (capture_ == Capture::Armed) captureTick(nowMs);
        else if (capture_ == Capture::Rolling) rollTick(nowMs);
    }
    meterTick(nowMs);
    if (bode_) bodeTick();
}

std::string SimBackend::status() const {
    static constexpr const char *modes[] = {"SCOPE", "DMM", "GEN"};
    char text[512];
    std::snprintf(text, sizeof text,
                  "mode %s parallel %u held %u frames %u tb %gs depth %u rate %g Sa/s trigger %s level %d | dmm function %u auto %u range %u busy %u seq %u | gen %u",
                  modes[unsigned(mode_)], unsigned(parallel_), unsigned(held_), unsigned(publishedSequence_), request_.timebaseNs / 1e9,
                  configValid_ ? unsigned(config_.samples) : 0, configValid_ ? config_.samplesPerSecond.value() : 0.0,
                  request_.trigger.mode == scope::TriggerMode::Auto ? "AUTO" : request_.trigger.mode == scope::TriggerMode::Normal ? "NORM" : "SING",
                  int(request_.trigger.level), unsigned(function_), unsigned(autoRange_), rangeIndex_ + 1, unsigned(busy()),
                  unsigned(meterSequence_), unsigned(generator_.enabled));
    return text;
}

// ---------------------------------------------------------------- settings (SYSTem:SET)

namespace {
int16_t settingCode(SettingPaths::Status status) { // As the firmware's remote/settings.cpp.
    using S = SettingPaths::Status;
    switch (status) {
    case S::Ok: return 0;
    case S::Unknown: case S::Illegal: return -224;
    case S::Type: return -104;
    case S::Range: return -222;
    default: return -221;
    }
}
} // namespace

int16_t SimBackend::settingRead(const char *path, char *out, size_t size) {
    if (size) *out = 0;
    const auto *setting = SettingPaths::find(path);
    return setting ? settingCode(SettingPaths::read(prefs_, *setting, out, size)) : -224;
}

int16_t SimBackend::settingWrite(const char *path, const char *value, bool &capture) {
    capture = false;
    const auto *setting = SettingPaths::find(path);
    if (!setting) return -224;
    if (autoBusy_ || bodeOwns()) return -221;
    if (SettingPaths::runMode(*setting)) return -221; // Remote keeps 200 MHz and the user's profile.
    Preferences chosen;
    bool changes = false;
    if (const auto status = SettingPaths::choose(prefs_, *setting, value, chosen, changes); status != SettingPaths::Status::Ok)
        return settingCode(status);
    if (changes && SettingPaths::capture(*setting)) { releaseFrame(); capture = true; }
    prefs_ = chosen;
    return 0;
}

int16_t SimBackend::settingKeys(const char *path, uint32_t start, char *out, size_t size, uint32_t &count, uint32_t &total) {
    return settingCode(SettingPaths::keys(prefs_, path, start, out, size, count, total));
}

bool SimBackend::meterTemperature(dmm::TemperatureSettings settings) {
    if (!settings.valid()) return false;
    prefs_.meter.temperature = settings;
    return true;
}

// ---------------------------------------------------------------- files (MMEMory)

// "/openosc/FOLDER[/NAME]" (the engine checked folder and name) under the host directory.
std::string SimBackend::hostPath(const char *path) const {
    const char *root = "/openosc";
    const char *rest = std::strncmp(path, root, std::strlen(root)) ? path : path + std::strlen(root);
    return options_.storage + rest;
}

int SimBackend::fileList(const char *folder, uint32_t start, char *out, size_t size, uint32_t &count, uint32_t &total) {
    count = total = 0; if (size) *out = 0;
    if (options_.storage.empty()) return -250; // No volume mounted.
    DIR *dir = opendir(hostPath(folder).c_str());
    if (!dir) return 0; // A folder not made yet lists empty, as the firmware's.
    std::vector<std::pair<std::string, unsigned long>> files;
    while (const dirent *e = readdir(dir)) {
        if (e->d_name[0] == '.') continue;
        struct stat st{};
        const std::string full = hostPath(folder) + "/" + e->d_name;
        if (stat(full.c_str(), &st) || !S_ISREG(st.st_mode)) continue;
        const char *dot = std::strrchr(e->d_name, '.');
        if (dot && !strcasecmp(dot, ".TMP")) continue; // Still written.
        files.emplace_back(e->d_name, (unsigned long)st.st_size);
    }
    closedir(dir);
    std::sort(files.begin(), files.end());
    size_t used = 0; bool full = false;
    for (const auto &[name, bytes] : files) {
        if (total++ < start || full) continue;
        const int n = std::snprintf(out + used, size - used, "%s\"%s\",%lu", used ? "," : "", name.c_str(), bytes);
        if (n < 0 || size_t(n) >= size - used) { out[used] = 0; full = true; continue; }
        used += size_t(n); ++count;
    }
    return 0;
}

int SimBackend::fileOpen(const char *path, uint32_t &bytes) {
    fileClose();
    if (options_.storage.empty()) return -250;
    struct stat st{};
    const std::string full = hostPath(path);
    if (stat(full.c_str(), &st) || !S_ISREG(st.st_mode)) return -256;
    file_ = std::fopen(full.c_str(), "rb");
    if (!file_) return -250;
    bytes = uint32_t(st.st_size);
    return 0;
}

size_t SimBackend::fileRead(uint32_t at, uint8_t *out, size_t size) {
    if (!file_ || std::fseek(file_, long(at), SEEK_SET)) return 0;
    return std::fread(out, 1, size, file_);
}

void SimBackend::fileClose() {
    if (file_) std::fclose(file_);
    file_ = nullptr;
}

int SimBackend::fileDelete(const char *path) {
    if (options_.storage.empty()) return -250;
    if (file_) return -221; // Being read.
    const std::string full = hostPath(path);
    struct stat st{};
    if (stat(full.c_str(), &st) || !S_ISREG(st.st_mode)) return -256;
    return unlink(full.c_str()) ? -250 : 0;
}

// ---------------------------------------------------------------- screen (DISP:DATA?)

namespace {
constexpr uint16_t rgb565(unsigned r, unsigned g, unsigned b) { return uint16_t(((r & 0xf8) << 8) | ((g & 0xfc) << 3) | (b >> 3)); }
}

// The scope screen as a picture: grid, both traces of the newest record, the run state as a coloured
// bar. Not the firmware's drawing (no text), but its size and pixel format, for hosts that show it.
void SimBackend::drawScreen() {
    constexpr int W = int(BmpImage::Width), H = int(BmpImage::Height), X0 = 10, Y0 = 20, Div = 25;
    screen_.assign(size_t(W) * H, rgb565(8, 8, 16));
    auto put = [&](int x, int y, uint16_t c) { if (x >= 0 && x < W && y >= 0 && y < H) screen_[size_t(y) * W + x] = c; };
    const uint16_t bar = held_ ? rgb565(200, 40, 40) : rgb565(40, 170, 60);
    for (int y = 0; y < 14; ++y) for (int x = 0; x < W; ++x) put(x, y, bar);
    for (int gx = 0; gx <= 12; ++gx) for (int gy = 0; gy <= 8; ++gy)
        for (int k = -1; k <= 1; ++k) { put(X0 + gx * Div + k, Y0 + gy * Div, rgb565(90, 90, 90)); put(X0 + gx * Div, Y0 + gy * Div + k, rgb565(90, 90, 90)); }
    if (!published_.valid || published_.metadata.samples == 0) return;
    const auto &m = published_.metadata;
    const uint16_t colours[2] = {rgb565(250, 220, 40), rgb565(40, 220, 240)};
    constexpr double CodesPerDiv = 80.0 / 3;
    for (unsigned c = 0; c < 2; ++c) {
        if (!m.channels[c].enabled) continue;
        int lastY = -1;
        for (int x = 0; x < 12 * Div; ++x) {
            const uint32_t i = uint32_t(uint64_t(x) * m.samples / (12 * Div));
            const int8_t code = int8_t(published_.words[i] >> (8 * c));
            const int y = Y0 + 4 * Div - int(std::lround(code * Div / CodesPerDiv));
            const int from = lastY < 0 ? y : std::min(lastY, y), to = lastY < 0 ? y : std::max(lastY, y);
            for (int yy = from; yy <= to; ++yy) put(X0 + x, std::clamp(yy, Y0, Y0 + 8 * Div), colours[c]);
            lastY = y;
        }
    }
}

// The data folders and one example of each kind of file the meter writes, so a host's file browser
// has something to list, open and delete.
bool SimBackend::seedStorage() {
    if (options_.storage.empty()) return false;
    for (const char *folder : {"", "/SCREENSHOTS", "/LOGS", "/CAPTURES", "/DECODE", "/FRA"})
        if (mkdir((options_.storage + folder).c_str(), 0755) && errno != EEXIST) return false;
    const auto write = [&](const char *name, const std::string &text) {
        std::FILE *f = std::fopen((options_.storage + name).c_str(), "wb");
        if (!f) return false;
        const bool ok = std::fwrite(text.data(), 1, text.size(), f) == text.size();
        return std::fclose(f) == 0 && ok;
    };
    drawScreen();
    std::string bmp(BmpImage::FileBytes, '\0');
    BmpImage(screen_.data()).read(0, bmp.data(), bmp.size());
    std::string capture = "time_s,ch1_v,ch2_v\n", log = "time_s,value,unit\n", fra = "frequency_hz,gain_db,phase_deg\n";
    char line[96];
    for (unsigned i = 0; i < 200; ++i) {
        const double t = i * 1e-5;
        std::snprintf(line, sizeof line, "%.6e,%.4f,%.4f\n", t, inputs_[0].clean(t, 0), inputs_[1].clean(t, 0));
        capture += line;
    }
    for (unsigned i = 0; i < 20; ++i) { std::snprintf(line, sizeof line, "%u,%.4f,V\n", i, meterInputs_.voltsDc + 0.0002 * (i % 3)); log += line; }
    for (unsigned i = 0; i <= 30; ++i) { // A 1 kHz RC low-pass.
        const double f = 10 * std::pow(10.0, i / 10.0), x = f / 1000;
        std::snprintf(line, sizeof line, "%.4g,%.3f,%.2f\n", f, -10 * std::log10(1 + x * x), -std::atan(x) * 180 / M_PI);
        fra += line;
    }
    return write("/SCREENSHOTS/SCR00001.BMP", bmp) && write("/CAPTURES/CAP00001.CSV", capture) &&
           write("/LOGS/DMM00001.CSV", log) && write("/FRA/FRA00001.CSV", fra);
}

uint32_t SimBackend::screenCapture() {
    drawScreen();
    screenTicket_ = nextTicket_++;
    if (!nextTicket_) nextTicket_ = 1;
    return screenTicket_;
}

size_t SimBackend::screenRead(uint32_t ticket, uint32_t at, uint8_t *out, size_t size) {
    if (!ticket || ticket != screenTicket_ || screen_.empty()) return 0;
    return BmpImage(screen_.data()).read(at, out, size);
}
} // namespace emu
