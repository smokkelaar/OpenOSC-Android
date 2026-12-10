# Firmware emulator

`openosc-emulator` runs the OpenOSC firmware's own SCPI engine (`src/scpi` of
[smokkelaar/openosc](https://github.com/smokkelaar/openosc), pinned in `FIRMWARE_SHA`) on a PC,
behind a simulated instrument, and serves it over TCP the way the meter's USB CDC port serves it.
The app (and its JVM tests) can talk to it as to a real ZT703S.

The emulator is not a mock. Every reply, error code, grouped query (`ACQ:STAT?`, `ACQ:SETT?`),
definite block, frame lease rule, `*OPC?` wait and timeout comes from the firmware's code. Only the
analog world and the hardware drivers are simulated:

| Part | What the emulator does |
|---|---|
| Scope | The firmware's `SamplePlan` (100 MSa/s a channel at the remote's 200 MHz profile, the record budget, the Auto wait), its nominal calibration (8-bit codes, `zero = (80 - position) / 0.75`), a free-running sample clock with the trigger placed on the first sample after the crossing, Noise reject, AC coupling, clipping at the ADC's limits, ADC noise, Auto/Normal/Single, Roll at ≥ 200 ms/div, `TFOR`, AutoSetup (about 1.5 s), frame leases as `InstrumentBackend` keeps them (a held record is served even from before the last arm, a running one only after it). |
| DMM | The controller's 18-byte packets about 3 times a second, built from the simulated inputs and decoded by the firmware's own `dmm::Decoder`. Auto range on the ZT703S's range table, OL, HOLD, REL, AC frequency. Function changes take 1.5 to 3.3 s, range changes 0.4 to 6 s (a press a step), AUTO on 2.25 s: the engine blocks the session meanwhile, as on the meter. |
| Generator | Settings checked and planned by the firmware's `OutputPlan`; `GEN` routes the output to an input. |
| Settings | `SYST:SET`, `SYST:SET?` and `SYST:SET:KEYS?` through the firmware's own `SettingPaths` and settings.json parser, over default preferences that survive `RESTART` as the flash keeps them. The run mode is refused while remote, as on the meter. The thermocouple settings (`SYST:DMM:TEMP:...`) live there too. |
| Files | `MMEM:CAT?`, `MMEM:DATA?` and `MMEM:DEL` on a host folder standing in for the meter's `/openosc` (`--storage`): the five data folders, `.TMP` files hidden, pages as the firmware fills them. |
| Bode | Analyze > Bode with the firmware's own `scope::BodeSweep` (tune, settle, AC capture, the windowed tone fit, auto range, averages) over the emulated generator and capture: `BODE:ACT` (OPEN, RUN, STOP, SETUP, PLOT, RESULTS, SAVECSV, EXIT), the setup's rows `BODE:CONT` through the firmware's `MenuRows` (START, STOP, DENSITY, SETTLE, AVERAGES, DRIVE, Custom's LOWCODE/HIGHCODE; open panel and no sweep only), `BODE:STAT?`, `BODE:DATA?` and a CSV in `FRA/`. While a sweep runs or its originals are not back, the host's scope, generator and settings paths refuse as on the meter; the generator and the capture return as they were. The device under test is CH2: `GEN LP 1000` and the like. |
| Screen | `DISP:DATA?` returns the firmware's 320 × 240 RGB565 BMP of a drawn scope screen (grid, both traces of the newest record, a green or red run bar; no text). |
| Link | One host at a time, about 900 kB/s of replies (USB full speed CDC), one 512-byte transfer a pass. `SYST:MODE` to another profile drops the link and the device comes back 1.5 s later as the other profile (USB re-enumeration). `SYST:PAR ON` keeps the profile. |

Not emulated: the hardware faults themselves (the USB restart on the Meter screen), the other
menus (`DISP:CONT`, `ANAL:ACT`: -113), the decoder, calibration, interleave, the Bode plot on the
meter's screen. `--envelope-stall-ms` stands in for the main loop the real meter holds while it
computes `WAV:ENV?` (about 1055 ms on a ZT703S at 0.23.18).
Like the meter, the emulator refuses to select temperature by remote (`DMM:CONF:TEMP` gives -221).

## Build

```sh
tools/firmware-emulator/build.sh            # fetches the pinned firmware, prints the binary's path
# or with your own firmware checkout:
cmake -S tools/firmware-emulator -B build/emu -DOPENOSC_FIRMWARE=/path/to/openosc && cmake --build build/emu
```

It needs a C++17 compiler, CMake and git; Linux or macOS (POSIX sockets).

The board is chosen when building: `OPENOSC_BOARD=706 tools/firmware-emulator/build.sh build/emu-706`
builds the ZT706S (`MODEL=ZT706S`, `GEN=SERIAL`: the generator module sets volts with the
firmware's `ModuleCapabilities`, the DMM counts to 66000). The module's output is drawn as the
amplitude peak to peak around 0 V, a nominal guess: its real levels are not established.

## Run

```sh
build/firmware-emulator/out/openosc-emulator --trace
```

| Option | Default | |
|---|---|---|
| `--port N` | 5025 | SCPI port |
| `--control-port N` | 5026 | control port (0: off) |
| `--bind ADDR` | 0.0.0.0 | listen address |
| `--bandwidth BYTES/S` | 900000 | reply throughput (0: no cap) |
| `--transport usb\|wifi` | usb | `wifi`: a profile change keeps the link, as the Wireless Module does |
| `--reenumerate-ms N` | 1500 | how long the device is gone after a profile change or `DROP` |
| `--drop-after-ms N` | | drop the link N ms after every connect |
| `--envelope-stall-ms N` | 0 | hold the main loop N ms for each `WAV:ENV?` (nothing else runs meanwhile) |
| `--ch1 SPEC`, `--ch2 SPEC` | `SINE 1000 1 0`, `PULSE 1000 3.3 0` | input signals |
| `--storage DIR\|none` | a new temporary folder with example files | the meter's files; `none`: no volume (-250) |
| `--trace` | | log commands, short replies and frames |

### From the app

In the app choose **Wi-Fi** and enter the PC's address with port 5025 (on the Android emulator
the PC is `10.0.2.2`). The phone and the PC must be on the same network; open TCP 5025 in the
PC's firewall.

### Control port

Connect with `nc localhost 5026` (one command a line):

| Command | |
|---|---|
| `CH1 <spec>`, `CH2 <spec>` | `OFF`, `DC <volts> [noise]`, `GEN`, or `SINE\|SQUARE\|TRIANGLE\|SAW\|PULSE [hertz] [amplitude] [offset] [duty] [noise]` (volts at the probe tip, noise in V rms) |
| `CH2 GEN LP\|HP\|LP2\|BP\|NOTCH <corner Hz> [q] [gain]` | the generator through a device under test: a first-order low or high pass, or a second-order low pass, band pass or notch with its Q (default 0.707), times a gain. Exact for a sine (a Bode sweep's); other shapes pass at their fundamental's gain and delay |
| `DMM VDC\|VAC\|HZ\|OHM\|F\|ADC\|AAC\|DIODE\|NOISE <value>` | what the DMM measures (SI units; NOISE relative) |
| `DMM OPEN`, `DMM CLOSED` | nothing between the leads (OL in Ω, continuity, diode) |
| `DROP [ms]` | the cable pulled: the host's link closes and connects are refused for a while |
| `RESTART [ms]` | a reset: the link drops and every setting returns to its default |
| `STATUS`, `STATS` | the instrument's state; bytes in and out |

## Tests

`core/src/test/kotlin/org/openosc/core/FirmwareEmulatorTest.kt` runs the app's `ScopeEngine`,
`MeterControl`, `GeneratorControl`, `FileStore`, `SettingsBackup` and `ScpiSession` against the
emulator: streaming, stop and the full record, a single capture taken while stopped, the Meter
screen's DMM operations while the scope streams, every scope control as the app sends it (the
firmware must refuse none), the generator's presets and refusals, the meter's files, the
screenshot and a settings backup, a dropped link and USB re-enumeration, and `BodeControl`
with `BodeAnalysis`: a sweep of an RC low pass (its −3 dB corner and slope), a sweep stopped
halfway (the points kept, the generator and the capture given back). CI builds the emulator
and runs them; locally:

```sh
OPENOSC_EMULATOR=$(tools/firmware-emulator/build.sh) ./gradlew -p core test --tests '*FirmwareEmulatorTest'
```

Without `OPENOSC_EMULATOR` the tests are skipped. `Zt706sEmulatorTest` does the same with
`OPENOSC_EMULATOR_706` (the ZT706S build: the generator in volts, the 66000-count DMM, a Bode
sweep of a band pass on the module's sine).

## License

This tool links the OpenOSC firmware, which is GPL-3.0, so `tools/firmware-emulator` is
GPL-3.0-or-later. The app does not contain or link it.
