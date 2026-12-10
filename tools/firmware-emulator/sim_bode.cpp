// SPDX-License-Identifier: GPL-3.0-or-later
// Links the OpenOSC firmware (GPL-3.0), so this tool is GPL-3.0 too; the app does not contain it.
// Analyze > Bode in the emulator, as the firmware's src/application/bode.cpp runs it: the firmware's
// own scope::BodeSweep (tune, settle, capture, BodeTone, auto range, averages) over the emulated
// generator and capture, its setup rows (BODE:CONT, through the firmware's MenuRows) and its actions
// (BODE:ACT). The device under test is CH2's input, "GEN LP 1000" and the like (Signal::Filter).
// Not modelled: the plot, cursors and markers on the screen (a host reads BODE:DATA?), a restore that
// the generator refuses (the emulated one always takes its originals back).
#include "sim_backend.hpp"
#include "openosc/acquisition/bode.hpp"
#include "openosc/acquisition/mailbox.hpp"
#include "openosc/acquisition/ranges.hpp"
#include "openosc/application/menu_rows.hpp"
#include "openosc/board/current.hpp"
#include "openosc/generator/capabilities.hpp"
#include "openosc/generator/frequency.hpp"
#include "openosc/i18n/text.hpp"
#include "openosc/settings/bode_preferences.hpp"
#include "openosc/ui/editors/property_list.hpp"
#include "openosc/ui/scope/format.hpp"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

#ifndef OPENOSC_VERSION
#define OPENOSC_VERSION "emulator"
#endif

namespace emu {
namespace {
using Sweep = scope::BodeSweep;
using Settings = scope::BodeSettings;
using Setup = BodePreferences;
constexpr bool ModuleGenerator = board::Current::Features.generator == board::GeneratorDriver::SerialModule;
// ui::BodeDrive: the setup's drives, in its order (BodePreferences::drive).
enum class BodeDrive : uint8_t { FromGen, Dedicated, Low, High, Custom };
constexpr int32_t CodeMax = Setup::CodeMax;
static_assert(Setup::Drives == unsigned(BodeDrive::Custom) + 1, "BodePreferences' drives are the setup's");

// The frequencies offered for the start and the stop: BodePreferences::Steps below the limit, then the limit.
unsigned frequencies(uint64_t maximum) {
    unsigned n = 0;
    while (n < Setup::StepCount && Setup::Steps[n] < maximum) ++n;
    return n + 1;
}
uint64_t frequencyAt(unsigned index, uint64_t maximum) {
    return index < Setup::StepCount && Setup::Steps[index] < maximum ? Setup::Steps[index] : maximum;
}
unsigned indexOf(uint64_t millihertz, uint64_t maximum) {
    const unsigned n = frequencies(maximum);
    for (unsigned i = 0; i < n; ++i) if (frequencyAt(i, maximum) >= millihertz) return i;
    return n - 1;
}
uint8_t savedStep(uint64_t millihertz, uint64_t maximum) {
    const unsigned index = indexOf(millihertz, maximum);
    return index + 1 < frequencies(maximum) ? uint8_t(index) : Setup::Limit;
}
template <size_t N> unsigned choiceOf(const uint32_t (&values)[N], uint32_t value) {
    for (unsigned i = 0; i < N; ++i) if (values[i] == value) return i;
    return 0;
}
// The firmware's Drives: ZT703S the generator's own level or another one (Custom: the setup's codes),
// limited by the DAC at the timer clock; ZT706S From GEN only, limited by the module at its amplitude.
struct Drives {
    static constexpr bool Levels = generator::Capabilities::Levels;
    static constexpr unsigned Count = Levels ? unsigned(BodeDrive::Custom) + 1 : 1;
    static constexpr bool NeedsClock = Levels;
    static generator::Settings excitation(const generator::Settings &gen, BodeDrive drive, uint16_t low, uint16_t high) {
        auto s = gen;
        s.shape = generator::Shape::Sine;
        if (!Levels) return s;
        if (drive == BodeDrive::Dedicated) s.level = generator::Level::Dedicated;
        else if (drive == BodeDrive::Low) s.level = generator::Level::Low;
        else if (drive == BodeDrive::High) s.level = generator::Level::High;
        else if (drive == BodeDrive::Custom) { s.level = generator::Level::Custom; s.minimumCode = low; s.maximumCode = high; }
        return s;
    }
    static uint64_t maximum(const generator::Settings &excitation, uint32_t timerHz) {
        if (Levels) return generator::DacCapabilities::maximumMillihertz(generator::Shape::Sine, excitation.level, timerHz);
        return generator::ModuleCapabilities::sineMaximumMillihertz(excitation.amplitudeMillivolts);
    }
    static const char *refusal(const generator::Settings &excitation) {
        if (!excitation.valid()) return tr(TextId::MsgBodeTheDriveSCodesAreNot);
        if (!Levels && !excitation.amplitudeMillivolts) return tr(TextId::MsgBodeGenAmplitudeIs0V);
        return nullptr;
    }
};
const char *driveName(BodeDrive drive) {
    static constexpr TextId Names[] = {TextId::BodeFromGenerator, TextId::LevelDedicated, TextId::LevelLow, TextId::LevelHigh, TextId::LevelCustom};
    return unsigned(drive) < 5 ? tr(Names[unsigned(drive)]) : "";
}
} // namespace

// The session (the firmware's BodeSession): the setup as the panel opened it, the run as it ran, the
// points, the originals the sweep changed, and the mailbox its records come through.
struct SimBackend::BodeState {
    scope::FrameMailbox mailbox; // Before the sweep: its lease goes back to the mailbox on destruction.
    Record record;               // The mailbox's record (a copy of the newest published one).
    uint32_t boxed = 0;          // Its sequence.
    Settings settings;
    Sweep sweep;
    scope::BodePoint points[Settings::MaximumPoints];
    ScopeRequest original;
    generator::Settings generator;
    bool generatorOn = false, touched = false;
    BodeDrive drive = BodeDrive::FromGen;
    uint16_t customLow = 0, customHigh = 0;
    Settings run;
    generator::Settings excitation;
    unsigned measured = 0;
    uint32_t sweepId = 0, timerHz = 0;
    uint64_t maximum = 0, tuning = 0;
    bool open = false, plot = false, results = false;
};

namespace {
template <class S> generator::Settings excitationOf(const S &s, const generator::Settings &gen) {
    return Drives::excitation(gen, s.drive, s.customLow, s.customHigh);
}
template <class S> void adopt(S &s, const Setup &setup) {
    s.settings.pointsPerDecade = Settings::PointsChoices[setup.density % Setup::Densities];
    s.settings.settleMs = Settings::SettleChoices[setup.settle % Setup::Settles];
    s.settings.averages = Settings::AverageChoices[setup.averages % Setup::Averages];
    s.drive = setup.drive < Drives::Count ? BodeDrive(setup.drive) : BodeDrive::FromGen;
    s.customLow = setup.customLow; s.customHigh = setup.customHigh;
}
template <class S> void limit(S &s, const generator::Settings &gen, const Setup &setup) {
    s.maximum = Drives::maximum(excitationOf(s, gen), s.timerHz);
    s.settings.startMillihertz = frequencyAt(setup.start, s.maximum);
    s.settings.stopMillihertz = frequencyAt(setup.stop, s.maximum);
}
} // namespace

// The generator and the capture for the sweep (scope::BodePort), past the host's refusals.
class SimBackend::BodeInstrument final : public scope::BodePort {
public:
    explicit BodeInstrument(SimBackend &sim) : sim_(sim), s_(*sim.bode_) {}
    bool tune(uint64_t millihertz) override {
        s_.touched = true;
        s_.tuning = millihertz;
        if (!sim_.applyGenerator(asked())) return false;
        return sim_.generator_.enabled || sim_.applyOutput(true);
    }
    Tuning tuned(double &hz) override {
        const auto &g = sim_.generator_;
        if (!g.enabled || !g.requested.same(asked())) return Tuning::Failed; // Not the sweep's any more.
        if (g.status == DataStatus::Busy) return Tuning::Pending;            // Still settling (the module: its acknowledge).
        if (g.status != DataStatus::Ok) return Tuning::Failed;
        hz = sim_.generatorHz();
        return hz > 0 ? Tuning::Ready : Tuning::Failed;
    }
    scope::BodePort::Drive drive() const override {
        const auto &g = sim_.generator_;
        return g.enabled && g.status == DataStatus::Ok ? scope::BodePort::Drive::Playing : scope::BodePort::Drive::Stopped;
    }
    bool configure(const ScopeRequest &request) override { s_.touched = true; return sim_.applyScope(request); }
    uint64_t nowUs() const override { return uint64_t(sim_.nowMs_) * 1000; }
    // DataAccess::acquireScope through the capture's mailbox: while running only a record captured
    // after the last arm, the newest one.
    bool frame(scope::FrameLease &lease) override {
        const auto &p = sim_.published_;
        if (!p.valid || (!sim_.held_ && p.metadata.sequence <= sim_.armedAfter_)) return false;
        auto &box = s_.mailbox;
        using Box = scope::FrameMailbox::State;
        if (s_.boxed != p.metadata.sequence && box.state() != Box::Leased) {
            if (box.state() == Box::Ready) { scope::FrameLease drop; box.acquire(drop); } // Unread: replaced.
            if (!box.begin()) return false;
            s_.record = p;
            const uint16_t *banks[4] = {s_.record.words.data(), nullptr, nullptr, nullptr};
            if (!box.publish(scope::FrameView(s_.record.metadata, banks, s_.record.words.size()))) { box.cancel(); return false; }
            s_.boxed = p.metadata.sequence;
        }
        return box.acquire(lease);
    }

private:
    SimBackend &sim_;
    BodeState &s_;
    generator::Settings asked() const { // The drive chosen at Run at the frequency asked.
        auto settings = s_.excitation;
        settings.frequencyHz = generator::Frequency::rational(s_.tuning);
        return settings;
    }
};

// The setup's rows (the firmware's Rows): the range, the density, the settle, the averages, the
// drive (its codes when Custom), Run; with a result the plot, the Results page and the CSV.
class SimBackend::BodeRows final : public ui::PropertyList {
public:
    enum Row : uint8_t { Start, Stop, Density, Settle, Averages, Level, LowCode, HighCode, Run, Plot, Results, SaveCsv, Count };
    BodeRows(BodeState &s, const generator::Settings &gen, const Setup &setup) : s_(s), gen_(gen), setup_(setup) {
        for (unsigned r = 0; r < Count; ++r) {
            const bool custom = r == LowCode || r == HighCode, result = r >= Plot;
            if ((custom && s.drive != BodeDrive::Custom) || (result && !s.measured)) continue;
            rows_[n_++] = Row(r);
        }
    }
    Row at(unsigned index) const { return index < n_ ? rows_[index] : Count; }
    unsigned index(Row row) const { for (unsigned i = 0; i < n_; ++i) if (rows_[i] == row) return i; return 0; }
    const char *title() const override { return tr(TextId::MsgBodeFra); }
    const char *notice() const override { return tr(TextId::MsgCh1DutInputCh2DutOutput); }
    unsigned count() const override { return n_; }
    ui::PropertyKind kind(unsigned i) const override {
        const auto row = at(i);
        return row == LowCode || row == HighCode ? ui::PropertyKind::Number : row < Run ? ui::PropertyKind::Choice : ui::PropertyKind::Action;
    }
    void value(unsigned i, char *out, size_t capacity) const override {
        if (kind(i) == ui::PropertyKind::Number) std::snprintf(out, capacity, "%ld", long(number(i)));
        else PropertyList::value(i, out, capacity);
    }
    int32_t number(unsigned i) const override { return at(i) == LowCode ? s_.customLow : at(i) == HighCode ? s_.customHigh : 0; }
    bool range(unsigned i, int32_t &low, int32_t &high) const override {
        if (at(i) == LowCode) { low = 0; high = s_.customHigh - 1; return true; }
        if (at(i) == HighCode) { low = s_.customLow + 1; high = CodeMax; return true; }
        return false;
    }
    void setNumber(unsigned i, int32_t value) override {
        int32_t low, high;
        if (!range(i, low, high)) return;
        (at(i) == LowCode ? s_.customLow : s_.customHigh) = uint16_t(std::clamp(value, low, high));
    }
    void adjust(unsigned i, int delta) override { setNumber(i, number(i) + delta); }
    int coarseStep(unsigned) const override { return 100; }
    TextId nameId(unsigned i) const override {
        using T = TextId;
        static constexpr T Names[] = {T::BodeStart, T::BodeStop, T::BodePointsPerDecade, T::BodeSettle, T::BodeAverages, T::BodeDrive,
                                      T::BodeCustomLow, T::BodeCustomHigh, T::BodeRunSweep, T::BodeShowPlot, T::BodeResults, T::BodeSaveCsv};
        return at(i) < Count ? Names[at(i)] : T::Count;
    }
    unsigned options(unsigned i) const override {
        switch (at(i)) {
        case Start: case Stop: return frequencies(s_.maximum);
        case Density: return sizeof Settings::PointsChoices / sizeof *Settings::PointsChoices;
        case Settle: return sizeof Settings::SettleChoices / sizeof *Settings::SettleChoices;
        case Averages: return sizeof Settings::AverageChoices / sizeof *Settings::AverageChoices;
        case Level: return Drives::Count;
        default: return 0;
        }
    }
    unsigned option(unsigned i) const override {
        switch (at(i)) {
        case Start: return indexOf(s_.settings.startMillihertz, s_.maximum);
        case Stop: return indexOf(s_.settings.stopMillihertz, s_.maximum);
        case Density: return choiceOf(Settings::PointsChoices, s_.settings.pointsPerDecade);
        case Settle: return choiceOf(Settings::SettleChoices, s_.settings.settleMs);
        case Averages: return choiceOf(Settings::AverageChoices, s_.settings.averages);
        case Level: return unsigned(s_.drive);
        default: return 0;
        }
    }
    void optionName(unsigned i, unsigned index, char *out, size_t capacity) const override {
        switch (at(i)) {
        case Start: case Stop: plot::Format::quantity(frequencyAt(index, s_.maximum) / 1000.0, "Hz", out, capacity, 3); break;
        case Density: std::snprintf(out, capacity, "%u", unsigned(Settings::PointsChoices[index % 4])); break;
        case Settle: std::snprintf(out, capacity, "%u ms", unsigned(Settings::SettleChoices[index % 8])); break;
        case Averages: std::snprintf(out, capacity, "%u", unsigned(Settings::AverageChoices[index % 3])); break;
        case Level:
            if (BodeDrive(index) == BodeDrive::FromGen) { // "GEN: Low": the generator's own level, as set now.
                char level[24]; generator::LevelText::name(gen_, level, sizeof level);
                i18n::format<TextId::BodeDriveFromGenerator>(out, capacity, level);
            } else std::snprintf(out, capacity, "%s", driveName(BodeDrive(index)));
            break;
        default: if (capacity) out[0] = 0;
        }
    }
    bool choose(unsigned i, unsigned index) override {
        auto &t = s_.settings;
        switch (at(i)) {
        case Start: t.startMillihertz = frequencyAt(index, s_.maximum); return true;
        case Stop: t.stopMillihertz = frequencyAt(index, s_.maximum); return true;
        case Density: if (index >= 4) return false; t.pointsPerDecade = Settings::PointsChoices[index]; return true;
        case Settle: if (index >= 8) return false; t.settleMs = Settings::SettleChoices[index]; return true;
        case Averages: if (index >= 3) return false; t.averages = Settings::AverageChoices[index]; return true;
        case Level:
            if (index >= Drives::Count) return false;
            s_.drive = BodeDrive(index); limit(s_, gen_, setup_); return true;
        default: return false;
        }
    }
    // Row i's value committed into the saved setup (Preferences::bode).
    bool keep(unsigned i, Setup &setup) const {
        const auto before = setup;
        const auto &t = s_.settings;
        switch (at(i)) {
        case Start: setup.start = savedStep(t.startMillihertz, s_.maximum); break;
        case Stop: setup.stop = savedStep(t.stopMillihertz, s_.maximum); break;
        case Density: setup.density = uint8_t(choiceOf(Settings::PointsChoices, t.pointsPerDecade)); break;
        case Settle: setup.settle = uint8_t(choiceOf(Settings::SettleChoices, t.settleMs)); break;
        case Averages: setup.averages = uint8_t(choiceOf(Settings::AverageChoices, t.averages)); break;
        case Level: setup.drive = uint8_t(s_.drive); break;
        case LowCode: case HighCode: setup.customLow = s_.customLow; setup.customHigh = s_.customHigh; break;
        default: break;
        }
        return setup != before;
    }

private:
    BodeState &s_;
    const generator::Settings &gen_;
    const Setup &setup_;
    Row rows_[Count]{};
    unsigned n_ = 0;
};

SimBackend::SimBackend(const Options &options) : options_(options) { restart(); }
SimBackend::~SimBackend() = default;
void SimBackend::bodeForget() { bode_.reset(); }
SimBackend::BodeState &SimBackend::bode() {
    if (!bode_) bode_ = std::make_unique<BodeState>();
    return *bode_;
}
bool SimBackend::bodeOwns() const { return bode_ && (bode_->touched || bode_->sweep.running()); }
bool SimBackend::bodeRunning() const { return bode_ && bode_->open && bode_->sweep.running(); }

namespace {
bool refuse(bool trace, const char *why) {
    if (trace) std::fprintf(stderr, "[bode] refused: %s\n", why);
    return false;
}
} // namespace

// The instrument as it was before the sweep: the generator's original (an original OFF switched off
// first), then the capture's request.
bool SimBackend::bodeRestore() {
    if (!bode_) return true;
    auto &s = *bode_;
    s.sweep.cancel();
    if (!s.touched) return true;
    if (!s.generatorOn) { applyOutput(false); applyGenerator(s.generator); }
    else { applyGenerator(s.generator); if (!generator_.enabled) applyOutput(true); }
    if (!applyScope(s.original) && options_.trace) std::fprintf(stderr, "[bode] the original capture request was refused\n");
    s.touched = false;
    return true;
}

void SimBackend::bodeClose() {
    if (!bode_) return;
    bode_->open = bode_->plot = bode_->results = false;
}

// Analyze > Bode: refused as openBode refuses it (the reason in the trace, the panel's notice).
bool SimBackend::bodeOpen() {
    const bool trace = options_.trace;
    if (mode_ != MeasurementMode::Oscilloscope || remote_) return refuse(trace, tr(TextId::MsgBodeNeedsScope));
    if (held_) return refuse(trace, tr(TextId::MsgBodeNeedsRun));
    if (!request_.frontend.enabled[0] || !request_.frontend.enabled[1]) return refuse(trace, tr(TextId::MsgBodeNeedsChannels));
    if (autoBusy_) return refuse(trace, tr(TextId::MsgFinishRunningOperation));
    if (generator_.status == DataStatus::HardwareError) return refuse(trace, tr(TextId::MsgGeneratorFaultSwitchItOffAndOn));
    if (ModuleGenerator && generator_.status == DataStatus::Busy) return refuse(trace, tr(TextId::MsgGeneratorBusyTryAgainWhenGenIs));
    auto &s = bode();
    if (!bodeRestore()) return refuse(trace, tr(TextId::MsgBodeTheLastSweepSRestoreIs));
    s.timerHz = generator_.timerHz;
    if (Drives::NeedsClock && !s.timerHz) return refuse(trace, tr(TextId::MsgGeneratorClockUnknownSwitchGenOnAnd));
    adopt(s, prefs_.bode);
    limit(s, generator_.requested, prefs_.bode);
    s.open = true; s.plot = false; s.results = false;
    return true;
}

bool SimBackend::bodeStart() {
    const bool trace = options_.trace;
    auto &s = *bode_;
    s.timerHz = generator_.timerHz;
    if (Drives::NeedsClock && !s.timerHz) return refuse(trace, tr(TextId::MsgGeneratorClockUnknownSwitchGenOnAnd));
    limit(s, generator_.requested, prefs_.bode);
    const auto grid = scope::BodeGrid::of(s.settings, 1000, s.maximum);
    if (!grid.valid()) return refuse(trace, tr(TextId::MsgBodeStopMustBeAboveStart));
    if (!bodeRestore()) return refuse(trace, tr(TextId::MsgBodeTheLastSweepSRestoreIs));
    // The originals only from a settled generator (the module's frame still on its way: an intent).
    if (ModuleGenerator && generator_.status == DataStatus::Busy) return refuse(trace, tr(TextId::MsgGeneratorBusyTryAgainWhenGenIs));
    s.original = request_;
    s.generator = generator_.requested;
    s.generatorOn = generator_.enabled;
    const auto excitation = excitationOf(s, s.generator);
    if (const char *why = Drives::refusal(excitation)) return refuse(trace, why);
    if (!s.sweep.start(s.settings, grid, s.original, s.points)) return refuse(trace, tr(TextId::MsgBodeCannotStart));
    if (++s.sweepId == 0) ++s.sweepId;
    s.run = s.settings; s.excitation = excitation;
    s.measured = 0; s.plot = true; s.results = false;
    if (trace) std::fprintf(stderr, "[bode] sweep %u: %u points, %.3f Hz .. %.3f Hz\n", unsigned(s.sweepId), grid.count, grid.start / 1000.0, grid.stop / 1000.0);
    return true;
}

// serviceBode: one sweep step a pass of the main loop.
void SimBackend::bodeTick() {
    auto &s = *bode_;
    if (!s.open || !s.sweep.running()) return;
    if (held_ || autoBusy_) { bodeRestore(); return; } // The capture was taken over.
    releaseFrame(); // A host's lease would hold the capture (InstrumentUsb::yieldFrames).
    BodeInstrument port(*this);
    s.sweep.step(port);
    if (s.sweep.index() != s.measured) {
        s.measured = s.sweep.index();
        if (options_.trace && s.measured) {
            const auto &p = s.points[s.measured - 1];
            std::fprintf(stderr, "[bode] point %u: %.3f Hz %.2f dB %.1f deg flags 0x%x\n", s.measured, double(p.frequencyHz), double(p.gainDb),
                         double(p.phaseDeg), unsigned(p.flags));
        }
    }
    const auto state = s.sweep.state();
    if (state == Sweep::State::Done || state == Sweep::State::Failed) {
        if (options_.trace) std::fprintf(stderr, "[bode] sweep %s\n", state == Sweep::State::Done ? "done" : "failed");
        bodeRestore();
    }
}

scpi::BodeReading SimBackend::bodeReading() const {
    if (!bode_) return {};
    const auto &s = *bode_;
    const char *state = "IDLE";
    if (s.sweep.running()) state = "RUN";
    else switch (s.sweep.state()) {
        case Sweep::State::Done: state = "DONE"; break;
        case Sweep::State::Cancelled: state = "STOPPED"; break;
        case Sweep::State::Failed: state = "FAILED"; break;
        default: break;
    }
    return {s.points, state, s.sweep.count(), s.measured, s.sweepId};
}

// BODE:CONT: the setup's rows while the panel is open and no sweep runs, committed into prefs_.bode.
int16_t SimBackend::bodeSetup(const char *name, const MenuRequest &request) {
    static constexpr MenuRows::Token Tokens[] = {
        {"START", BodeRows::Start}, {"STOP", BodeRows::Stop}, {"DENSITY", BodeRows::Density}, {"SETTLE", BodeRows::Settle},
        {"AVERAGES", BodeRows::Averages}, {"DRIVE", BodeRows::Level}, {"LOWCODE", BodeRows::LowCode}, {"HIGHCODE", BodeRows::HighCode}};
    const auto *token = MenuRows::find(name, Tokens);
    if (!token) return -224;
    if (!bode_ || !bode_->open || bodeRunning()) return -221;
    if (request.op == MenuRequest::Op::Write && (autoBusy_ || bodeOwns())) return -221;
    BodeRows rows(*bode_, generator_.requested, prefs_.bode);
    const unsigned index = rows.index(BodeRows::Row(token->row));
    if (rows.at(index) != token->row) return -221; // Custom's codes for the Custom drive only.
    MenuRows::Outcome outcome;
    const int16_t code = MenuRows::serve(rows, index, request, outcome);
    if (outcome == MenuRows::Outcome::Changed) rows.keep(index, prefs_.bode);
    return code;
}

int16_t SimBackend::menuRead(scpi::Menu menu, const char *name, scpi::MenuRow &row) {
    if (menu != scpi::Menu::Bode) return -113;
    MenuRequest request;
    request.op = MenuRequest::Op::Read;
    request.row = &row;
    return bodeSetup(name, request);
}

int16_t SimBackend::menuOption(scpi::Menu menu, const char *name, unsigned index, char *text, size_t size, unsigned &total) {
    if (size) *text = 0;
    total = 0;
    if (menu != scpi::Menu::Bode) return -113;
    MenuRequest request;
    request.op = MenuRequest::Op::Option;
    request.option = index; request.total = &total; request.text = text; request.size = size;
    return bodeSetup(name, request);
}

int16_t SimBackend::menuWrite(scpi::Menu menu, const char *name, const int32_t *value, bool &capture) {
    capture = false;
    if (menu != scpi::Menu::Bode) return -113;
    MenuRequest request;
    request.op = MenuRequest::Op::Write;
    request.value = value; request.writer = this; request.capture = &capture;
    return bodeSetup(name, request);
}

// BODE:ACT: the panel's actions as its keys run them; -221 where the keys could not.
int16_t SimBackend::menuAction(scpi::Menu menu, const char *name, bool &capture) {
    capture = false;
    if (menu != scpi::Menu::Bode) return -113;
    enum : uint8_t { Open, Run, Stop, SetupPage, Plot, Results, SaveCsv, Exit };
    static constexpr MenuRows::Token Tokens[] = {{"OPEN", Open}, {"RUN", Run}, {"STOP", Stop}, {"SETUP", SetupPage}, {"PLOT", Plot},
                                                 {"RESULTS", Results}, {"SAVECSV", SaveCsv}, {"EXIT", Exit}};
    const auto *token = MenuRows::find(name, Tokens);
    if (!token) return -224;
    const bool busy = autoBusy_;
    if (token->row == Open) {
        if (bode_ && bode_->open) return 0;
        if (busy) return -221;
        return bodeOpen() ? 0 : -221;
    }
    if (!bode_ || !bode_->open) return -221;
    auto &s = *bode_;
    switch (token->row) {
    case Run:
        if (busy || bodeRunning() || !bodeStart()) return -221;
        releaseFrame(); capture = true; // The first capture change is on the next sweep step.
        return 0;
    case Stop:
        if (!bodeRunning()) return -221;
        bodeRestore();
        s.plot = true;
        return 0;
    case SetupPage:
        if (bodeRunning()) return -221;
        s.plot = false;
        return 0;
    case Plot: case Results:
        if (!s.measured) return -221;
        s.results = token->row == Results;
        s.plot = true;
        return 0;
    case SaveCsv:
        if (bodeRunning() || !s.measured) return -221;
        return bodeSaveCsv() ? 0 : -221;
    case Exit:
        bodeRestore();
        bodeClose();
        return 0;
    default: return -224;
    }
}

// Setup's Save CSV: FRA/FRAnnnnn.CSV in the firmware's openosc-fra-csv-v1 layout (BodeCsvFile).
bool SimBackend::bodeSaveCsv() {
    if (options_.storage.empty()) return refuse(options_.trace, "no storage (--storage none)");
    const auto &s = *bode_;
    const std::string folder = options_.storage + "/FRA";
    ::mkdir(folder.c_str(), 0755);
    std::string path;
    for (unsigned id = 1; id <= 99999; ++id) {
        char name[32];
        std::snprintf(name, sizeof name, "/FRA%05u.CSV", id);
        path = folder + name;
        if (::access(path.c_str(), F_OK) != 0) break;
    }
    std::FILE *f = std::fopen(path.c_str(), "w");
    if (!f) return refuse(options_.trace, "the CSV could not be created");
    const auto &grid = s.sweep.grid();
    const bool complete = s.sweep.state() == Sweep::State::Done && s.measured == s.sweep.count();
    std::fprintf(f, "# format=openosc-fra-csv-v1\n# firmware=OpenOSC %s\n# status=%s\n# points_measured=%u\n# points_planned=%u\n",
                 OPENOSC_VERSION, complete ? "complete" : "stopped", s.measured, grid.count);
    std::fprintf(f, "# requested_start_hz=%.3f\n# requested_stop_hz=%.3f\n# start_hz=%.3f\n# stop_hz=%.3f\n",
                 s.run.startMillihertz / 1000.0, s.run.stopMillihertz / 1000.0, grid.start / 1000.0, grid.stop / 1000.0);
    std::fprintf(f, "# points_per_decade=%u\n# settle_ms=%u\n# averages=%u\n# generator_shape=SINE\n", unsigned(s.run.pointsPerDecade),
                 unsigned(s.run.settleMs), unsigned(s.run.averages));
    std::fprintf(f, "# reference=CH1\n# response=CH2\n# gain=20*log10(CH2/CH1) dB\n# phase=CH2-CH1 degrees in (-180;180]\n");
    std::fprintf(f, "index,nominal_hz,frequency_hz,gain_db,phase_deg,ch1_vpp,ch2_vpp,quality,flags,flag_names,ch1_mv_per_div,ch2_mv_per_div\n");
    using Point = scope::BodePoint;
    static constexpr struct { uint16_t flag; const char *name; } FlagNames[] = {
        {Point::ClipCh1, "clip_ch1"}, {Point::ClipCh2, "clip_ch2"}, {Point::WeakCh1, "weak_ch1"}, {Point::WeakCh2, "weak_ch2"},
        {Point::Alias, "alias"}, {Point::FewCycles, "few_cycles"}, {Point::Incomplete, "incomplete"},
        {Point::Uncalibrated, "uncalibrated"}, {Point::NoFrame, "no_frame"}, {Point::NoTone, "no_tone"}, {Point::Partial, "partial"}};
    for (unsigned i = 0; i < s.measured; ++i) {
        const auto &p = s.points[i];
        const bool valid = p.valid(), amplitudes = valid && p.ch1Vpp > 0;
        std::fprintf(f, "%u,%.3f,", i + 1, grid.at(i) / 1000.0);
        if (p.frequencyHz > 0) std::fprintf(f, "%.3f", double(p.frequencyHz));
        std::fputc(',', f);
        if (valid) std::fprintf(f, "%.3f", double(p.gainDb));
        std::fputc(',', f);
        if (p.phased()) std::fprintf(f, "%.2f", double(p.phaseDeg));
        std::fputc(',', f);
        if (amplitudes) std::fprintf(f, "%.6f", double(p.ch1Vpp));
        std::fputc(',', f);
        if (amplitudes) std::fprintf(f, "%.6f", p.ch1Vpp * std::pow(10.0, p.gainDb / 20.0));
        std::fprintf(f, ",%s,%u,", !valid ? "invalid" : (p.flags & Point::WeakCh2) ? "weak_ch2" : (p.flags & Point::Partial) ? "partial" : "ok",
                     unsigned(p.flags));
        bool first = true;
        for (const auto &n : FlagNames)
            if (p.flags & n.flag) { std::fprintf(f, "%s%s", first ? "" : "|", n.name); first = false; }
        for (unsigned c = 0; c < 2; ++c) {
            std::fputc(',', f);
            if (const uint32_t mv = scope::VoltageRanges::millivolts(p.range[c])) std::fprintf(f, "%u", unsigned(mv));
        }
        std::fputc('\n', f);
    }
    const bool ok = std::fclose(f) == 0;
    if (ok && options_.trace) std::fprintf(stderr, "[bode] saved %s\n", path.c_str());
    return ok;
}
} // namespace emu
