// SPDX-License-Identifier: GPL-3.0-or-later
// Links the OpenOSC firmware (GPL-3.0), so this tool is GPL-3.0 too; the app does not contain it.
// The emulated instrument behind the real OpenOSC SCPI engine: a scope that captures simulated
// signals with the firmware's own sample plan, trigger placement and frame lease rules, a DMM that
// speaks the controller's 18-byte packets (decoded by the firmware's own decoder), and a generator.
// Everything runs in the foreground of one loop, as the firmware's main loop does: tick() advances
// the instrument, the engine reads it between ticks.
#pragma once
#include "openosc/scpi/backend.hpp"
#include "openosc/acquisition/frame.hpp"
#include "openosc/acquisition/sample_plan.hpp"
#include "openosc/measurement/dmm/function.hpp"
#include "openosc/measurement/dmm/ranges.hpp"
#include "openosc/settings/preferences.hpp"
#include <complex>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <random>
#include <string>
#include <vector>

namespace openosc { struct MenuRequest; }

namespace emu {
using namespace openosc;

// One analog input: what is wired to a probe tip. Volts at the tip, seconds of emulator time.
// Generator: the generator's output, straight or through a device under test (a Bode sweep's DUT):
// a first-order low or high pass, a second-order low pass, band pass or notch at `corner` Hz with
// `q`, times `gain`. Exact for a sine; other shapes go through at their fundamental's gain and delay.
struct Signal {
    enum class Shape : uint8_t { Off, Dc, Sine, Square, Triangle, Sawtooth, Pulse, Generator };
    enum class Filter : uint8_t { None, LowPass, HighPass, LowPass2, BandPass, Notch };
    Shape shape = Shape::Sine;
    double hertz = 1000, amplitude = 1, offset = 0, duty = 0.5, noise = 0.004;
    Filter filter = Filter::None;
    double corner = 1000, q = 0.707, gain = 1;
    std::complex<double> response(double hz) const; // The DUT's H(f) (None: 1).
    bool periodic() const { return shape != Shape::Off && shape != Shape::Dc && hertz > 0; }
    double period() const { return periodic() ? 1.0 / hertz : 0; }
    // The noise-free value; `generator` is the generator output's own value at t.
    double clean(double t, double generator) const;
    static bool parse(const std::string &text, Signal &out, std::string &error);
    std::string describe() const;
};

// What the emulated DMM measures in each function (SI units, before range and display).
struct MeterInputs {
    double voltsDc = 5.0123, voltsAc = 230.4, hertzAc = 50.0, ohms = 4712, farads = 1.0e-6,
           ampsDc = 0.1234, ampsAc = 0.0821, diodeVolts = 0.612, noise = 2e-4; // noise: relative
    bool open = false; // Resistance, continuity, diode: nothing between the leads (OL).
};

struct Options {
    bool zt706s = false;
    uint32_t frameOverheadMs = 20;   // Processing between a record's end and the next arm.
    double frameOverheadPerPointUs = 0.5;
    uint32_t meterPacketMs = 333;    // The DMM controller's packet period (about 3 readings/s).
    bool trace = false;
    std::string storage;             // Host directory standing in for the meter's /openosc (MMEMory).
};

class SimBackend final : public scpi::Backend {
public:
    explicit SimBackend(const Options &options);
    ~SimBackend() override;
    void tick(uint32_t nowMs);                 // Advance captures, the DMM and pending operations.
    uint32_t nowMs() const { return nowMs_; }
    // The USB profile the host enumerates: the DMM's while it is the measurement (or latched by parallel).
    bool meterProfileNow() const { return parallel_ ? parallelProfile_ : mode_ == MeasurementMode::Multimeter; }
    Signal &input(unsigned channel) { return inputs_[channel & 1]; }
    MeterInputs &meterInputs() { return meterInputs_; }
    void restart();                            // A power cycle: every setting back to its default.
    bool seedStorage();                        // A few example files in Options::storage's folders.
    std::string status() const;

    // scpi::Backend
    bool multimeter() const override { return mode_ == MeasurementMode::Multimeter; }
    bool parallel() const override { return parallel_; }
    bool parallel(bool enabled) override;
    const ScopeRequest &scopeRequest() const override { return request_; }
    const scope::FrameMetadata *configuration() const override { return configValid_ ? &config_ : nullptr; }
    bool configureScope(const ScopeRequest &request) override;
    bool run(bool single) override;
    bool autoScale() override;
    bool forceTrigger() override;
    uint32_t frameSequence() const override { return scopeServed() && !bodeOwns() ? publishedSequence_ : 0; }
    void stop() override;
    bool held() const override { return held_; }
    bool waiting() const override;
    bool triggered() const override { return published_.metadata.triggered; }
    const scope::FrameView *frame(bool refresh) override;
    void releaseFrame() override;
    bool leased() const override { return leaseValid_; }
    const dmm::Result &meter() const override { return reading_; }
    DataStatus meterStatus() const override;
    bool selectFunction(dmm::Function function) override;
    bool setAuto(bool value) override;
    bool setRange(unsigned index) override;
    bool holdMeter(bool held) override;
    bool relativeMeter(bool enabled) override;
    dmm::StatisticsView meterStatistics() const override;
    void resetMeterStatistics() override;
    size_t meterPacket(const uint8_t *&data) const override { data = packet_; return packetValid_ ? sizeof packet_ : 0; }
    MeasurementMode screen() const override { return mode_; }
    bool screen(MeasurementMode mode) override;
    bool busy() const override;
    uint32_t operationTimeoutMs() const override { return 10000; }
    DataStatus operationStatus() const override { return operationStatus_; }
    generator::Snapshot generator() const override { return generator_; }
    bool configureGenerator(const generator::Settings &settings) override;
    bool output(bool enabled) override;
    bool generatorStartup() const override { return generatorStartup_; }
    bool generatorStartup(bool restore) override { generatorStartup_ = restore; return true; }
    bool remote() const override { return remote_; }
    bool remote(bool enabled) override { remote_ = enabled; return true; }
    bool counter(unsigned channel, scope::CounterReading &reading) const override;
    scope::CaptureProgress captureProgress() const override;
    uint32_t coreMhz() const override { return 200; }
    scpi::InstrumentFeatures instrumentFeatures() const override;
    const char *serial() const override { return "EMU0000000000000000000001"; }
    const char *version() const override;
    // SYSTem:SET: the Settings pages by their settings.json paths, through the firmware's own
    // SettingPaths over the emulator's Preferences (kept across RESTART, as the flash keeps them).
    int16_t settingRead(const char *path, char *out, size_t size) override;
    int16_t settingWrite(const char *path, const char *value, bool &capture) override;
    int16_t settingKeys(const char *path, uint32_t start, char *out, size_t size, uint32_t &count, uint32_t &total) override;
    dmm::TemperatureSettings meterTemperature() const override { return prefs_.meter.temperature; }
    bool meterTemperature(dmm::TemperatureSettings settings) override;
    // MMEMory: the files of a host directory (Options::storage) as the meter's /openosc tree.
    int fileList(const char *folder, uint32_t start, char *out, size_t size, uint32_t &count, uint32_t &total) override;
    int fileOpen(const char *path, uint32_t &bytes) override;
    size_t fileRead(uint32_t at, uint8_t *out, size_t size) override;
    void fileClose() override;
    int fileDelete(const char *path) override;
    // DISP:DATA?: a drawn scope screen as the firmware's BMP (320 x 240, RGB565).
    uint32_t screenCapture() override;
    size_t screenRead(uint32_t ticket, uint32_t at, uint8_t *out, size_t size) override;
    void screenEnd(uint32_t ticket) override { if (ticket == screenTicket_) screenTicket_ = 0; }
    // Analyze > Bode (sim_bode.cpp): the firmware's own scope::BodeSweep over the emulated generator
    // and capture, its setup rows (BODE:CONT) and actions (BODE:ACT) as the instrument serves them.
    int16_t menuRead(scpi::Menu menu, const char *name, scpi::MenuRow &row) override;
    int16_t menuOption(scpi::Menu menu, const char *name, unsigned index, char *text, size_t size, unsigned &total) override;
    int16_t menuWrite(scpi::Menu menu, const char *name, const int32_t *value, bool &capture) override;
    int16_t menuAction(scpi::Menu menu, const char *name, bool &capture) override;
    scpi::BodeReading bodeReading() const override;

private:
    struct Record {
        scope::FrameMetadata metadata;
        std::vector<uint16_t> words; // Linear layout: CH1 in the low byte, CH2 in the high byte.
        bool valid = false;
    };
    enum class Capture : uint8_t { Idle, Armed, Rolling };
    enum class MeterOp : uint8_t { None, Function, Range, Auto };

    bool scopeServed() const { return mode_ != MeasurementMode::Multimeter || parallel_; }
    bool meterServed() const { return mode_ == MeasurementMode::Multimeter || parallel_; }
    double seconds(uint32_t ms) const { return ms / 1000.0; }
    bool plan(const ScopeRequest &request, scope::FrameMetadata &out) const;
    void arm(uint32_t nowMs);
    void captureTick(uint32_t nowMs);
    void rollTick(uint32_t nowMs);
    bool findTrigger(double from, double &crossing) const;
    void fill(Record &record, double startSeconds, uint32_t samples, uint32_t first = 0);
    double generatorVolts(double t) const;
    double generatorHz() const;           // What the output plays (the DAC's plan), else the setting.
    void generatorChanged();              // The output's mean (AC coupling, a DUT's DC gain) again.
    double source(unsigned channel, double t) const; // The tip's noise-free volts.
    double analog(unsigned channel, double t);
    void publish(Record &record, double startSeconds); // A record's timestamp is its first point's.
    // The paths that change the capture or the generator, without the host's checks (a sweep's own).
    bool applyScope(const ScopeRequest &request);
    bool applyGenerator(const generator::Settings &settings);
    bool applyOutput(bool enabled);

    void meterTick(uint32_t nowMs);
    void buildPacket(double si, bool overload, bool blank);
    double meterValue(dmm::Function function, bool &overload);
    void finishOperation(DataStatus status);

    Options options_;
    std::mt19937 random_{12345};
    std::normal_distribution<double> gauss_{0.0, 1.0};
    Signal inputs_[2];
    MeterInputs meterInputs_;
    uint32_t nowMs_ = 0;

    // Scope
    MeasurementMode mode_ = MeasurementMode::Oscilloscope;
    bool parallel_ = false, parallelProfile_ = false, remote_ = false, generatorStartup_ = false;
    ScopeRequest request_;
    scope::FrameMetadata config_;
    bool configValid_ = false, held_ = false, singleDone_ = false, forced_ = false, autoBusy_ = false;
    Capture capture_ = Capture::Idle;
    double armedAt_ = 0, readyAt_ = 0, recordStart_ = 0;
    bool armedTrigger_ = false;
    uint32_t sequence_ = 0, publishedSequence_ = 0, armedAfter_ = 0;
    Record building_, published_, lease_;
    bool leaseValid_ = false, freshFrame_ = false;
    uint32_t previousSequence_ = 0;
    uint64_t previousTime_ = 0;
    scope::FrameView leaseView_;
    // Roll
    double rollStart_ = 0, rollRate_ = 0;
    uint64_t rollPoints_ = 0;
    uint32_t rollPublishedAt_ = 0;

    // DMM
    dmm::Function function_ = dmm::Function::VoltageDc;
    bool autoRange_ = true, meterHeld_ = false, relative_ = false;
    double relativeOffset_ = 0;
    unsigned rangeIndex_ = 0;
    dmm::Result reading_;
    uint8_t packet_[18]{};
    bool packetValid_ = false;
    uint32_t nextPacketMs_ = 0, meterSequence_ = 0;
    MeterOp operation_ = MeterOp::None;
    uint32_t operationDoneMs_ = 0;
    dmm::Function targetFunction_ = dmm::Function::VoltageDc;
    unsigned targetRange_ = 0;
    bool targetAuto_ = true;
    DataStatus operationStatus_ = DataStatus::Ok;
    struct Stats { uint64_t count = 0; double minimum = 0, maximum = 0, sum = 0; Quantity quantity = Quantity::Unknown; } stats_;

    // Generator
    generator::Snapshot generator_;
    uint32_t generatorSettleMs_ = 0;
    double generatorMean_ = 0;

    // Bode (sim_bode.cpp): the session, built at the panel's first opening.
    struct BodeState;
    class BodeInstrument;
    class BodeRows;
    std::unique_ptr<BodeState> bode_;
    BodeState &bode();
    bool bodeOwns() const;                // A sweep runs or its originals are not back: the host's paths refuse.
    bool bodeRunning() const;
    void bodeTick();
    bool bodeRestore();
    void bodeClose();
    void bodeForget();                    // A power cycle: the session is RAM (the setup is prefs_.bode).
    int16_t bodeSetup(const char *name, const MenuRequest &request);
    bool bodeOpen();
    bool bodeStart();
    bool bodeSaveCsv();

    // Settings, files and the screen
    Preferences prefs_{};
    std::string hostPath(const char *path) const;
    std::FILE *file_ = nullptr;
    std::vector<uint16_t> screen_;
    uint32_t screenTicket_ = 0, nextTicket_ = 1;
    void drawScreen();
};
} // namespace emu
