# OpenOSC Android

> **Questions about this repository?** Join [Server of Smokkelaar](https://discord.gg/XTkCwmTa97) and use `#openosc`. Dutch and English are welcome.

An Android app for the ZOYI ZT703S and ZT706S scopemeters running
[OpenOSC](https://github.com/bve/OpenOSC) firmware. The meter is the analog front end;
the phone is the screen, the controls and the extra computing power.

Native Kotlin and Jetpack Compose for the app, a C++ library (NDK) for the signal
processing. It speaks the OpenOSC desktop SCPI extensions (`docs/SCPI_DESKTOP.md` in the
firmware) over USB-C or Wi-Fi, so no desktop or extra hardware is needed.

## What it does

**Scope**
- Live waveforms with pinch to change the timebase, drag to move the trigger point,
  edge drags for the channel offset (left) and the trigger level (right), double-tap to reset.
- Up to 64K points per channel; when stopped the whole record is fetched and you zoom
  and pan through it on the phone, with an overview strip of the record.
- sin(x)/x reconstruction, persistence, averaging, a reference waveform (REF).
- RMS values in volts, dBV or dBu.
- High definition with firmware 0.24 and later: every point is the mean of all samples behind
  it, for less noise and finer steps than 8 bits.
- Equivalent-time sampling for repetitive signals: frames that trigger at different
  fractions of a sample are aligned on the interpolated trigger crossing and merged into a
  grid 4–16× finer, so fast edges get more detail than the ADC rate gives.
- 19 measurements per channel on every sample (frequency, Vpp, RMS, duty, rise/fall,
  overshoot, …) plus CH1→CH2 delay and phase.
- Math channel: A+B, A−B, A×B (power), A÷B, integrate, derive, invert, and zero-phase
  digital filters on the phone: low-pass, high-pass and a notch for 50/60 Hz hum, which
  shift nothing in time, so a filtered edge stays where the raw one is.
- FFT on every fetched sample (up to 64K points on a stopped record, where the meter itself
  takes 2K) with five windows, harmonic markers, THD and SINAD, power averaging, max hold,
  and a waterfall of the spectrum over time (for drifting oscillators, spread-spectrum
  clocks, motor and fan noise).
- Protocol decoding of UART (with automatic baud-rate detection), I²C, SPI, 1-Wire and NEC
  infrared remotes, drawn as a lane under the trace.
- CAN (classic, 11- and 29-bit identifiers) with the bit rate detected, bit stuffing
  removed and the CRC and ACK checked; probe CAN-H, CAN-L, a transceiver's RX pin, or both
  wires for the differential signal (CH1 − CH2). LIN with break, sync, the identifier's
  parity and the classic or enhanced checksum.
  A CAN database (.dbc) turns the frames into named values with units.
- 21 more protocols, each as readable text with its checksum tested: Modbus RTU, DMX512, MIDI,
  NMEA 0183, K-Line/KWP2000, PROFIBUS-DP, M-Bus, S.BUS, CRSF/ELRS, DShot, SMBus with PEC,
  WS2812 LEDs, SENT, SWD, PS/2, Wiegand, rotary encoders, DALI, DCC (model railways), RC-5 and
  RC-6 remotes. Decoded frames export as CSV, and the app says when the time base is too
  coarse for the bits. The demo sends one of each.
- A low-pass, high-pass or notch filter on each channel itself, and channels in amps (or any
  unit) with a current clamp or another sensor. Cursors mark where they cross the traces.
- Trigger types: edge, pulse width, runt, rise/fall time and video (PAL/NTSC, field or line).
- Search and navigate a stopped record: every rising or falling edge, positive or negative
  pulse, runt or gap, optionally wider or narrower than a limit, with the min, mean and max
  width; tap a match (or step with the arrows) and the zoomed view jumps there. The list
  exports as CSV.
- Timing and jitter of a clock from one capture: every rising edge of the record is timed,
  giving the period jitter, the cycle-to-cycle jitter and the time-interval error (TIE)
  against an ideal clock, the frequency over time, and the TIE's spectrum, which names what
  modulates the clock: a spread-spectrum sweep (with its swing and rate), periodic jitter
  from a regulator or PLL, or mains hum. The scope's own limit per edge is shown, so a clean
  clock is not taken for a jittery one. The edges export as CSV.
- Time base calibration: measure a known clock (a 10 MHz GPS or rubidium reference, a TCXO,
  a GPS module's 1 PPS) and the app corrects every time and frequency for the meter's own
  crystal, so the ppm of the oscillator check means something.
- Saved setups on the phone: channels, time base, trigger and sweep under a name, recalled
  with one tap.
- History: the last 100 frames stay on the phone, so you can slide back after a glitch.
- Mask test against REF: every frame is checked, with a beep and a stop on the first failure.
- Odd-frame hunter, no reference needed: it learns what normal frames look like (levels,
  timing and the trace's shape, with robust statistics) and keeps every frame that differs,
  with what stood out and by how much. For intermittent faults: a glitch once a minute, a
  supply that dips now and then. A lasting change is learned as the new normal.
- Follow one measurement over time (trend with min/max/mean/σ and a histogram for jitter or
  noise), with low and high limits:
  every frame outside them is counted with the worst value, with a beep and vibration, and
  optionally the scope stops on the first one (a supply that sags once an hour, a clock that
  drifts). The trend exports as CSV with the phone's clock.
- XY mode, single-phase power analysis (P, S, Q, power factor, phase) with current-clamp ratios.
- Eye diagram of serial signals: two-bit slices on a clock recovered from the edges, with
  persistence, eye height and width and the edge jitter.
- Save or share a picture of the plot, with a footer listing the settings, measurements,
  signal guess and the verdict of a guided check (a record of a repair); landscape layout.
- Made for tablets, foldables and split screen too: on a wide window the tabs move to the side
  and a front panel stays beside the trace, with V/div and position of both channels, the
  trigger and the generator; the other screens use two or three columns. A phone on its side
  gives its whole width to the trace. The controls go on the left if you prefer.
- Keyboard and mouse on a tablet or Chromebook: Space runs or stops, S single, + and − the
  time base, 1 and 2 with Page Up/Down the V/div, Ctrl+1 to 5 the tabs; the wheel zooms
  under the pointer.
- Cursors in time and voltage, with absolute values, Δ and 1/Δt.
- A signal guess with hints (sine, square, PWM, noise, clipping, …).
- Guided checks: one tap sets the scope up and every frame gets a plain verdict:
  supply ripple (size and likely source), PWM / RC servo position / PC-fan speed command,
  crystal or oscillator (ppm deviation, overtone detection), logic levels for 1.8/3.3/5 V
  families (levels, slow edges, ringing) and switch or relay bounce (count, duration and a
  debounce time from one capture), and an RC step response: an exponential fitted to the
  edge gives τ, rise time, bandwidth, settling time and, with R entered, C or L.
- Car checks from the battery posts: state of charge at rest; with the engine running the
  charging voltage and the alternator's ripple, where a pattern that repeats every few humps
  points at an open rectifier diode or a weak stator phase; and one capture of a start: the
  battery's dip, the cranking time and speed, and the relative compression of the cylinders
  (each compression stroke leaves a dip in the battery voltage; a weak cylinder a shallower
  one, found by its position when the cylinder count is entered).
- Fuel injectors on their control wire: the injection time, the voltage while open (a
  weak driver or ground), the switch-off spike (shorted turns give a low one) and the
  needle's closing bump; with two pulses on screen the rpm and duty. Lambda (oxygen)
  sensors: rich and lean levels, the switching rate and the lean-to-rich and rich-to-lean
  times, so a lazy or stuck sensor shows up.
- Ignition coils on the primary (the coil's negative, with the 10× probe): the dwell and the
  point where the igniter limits the current, the firing spike, the spark's duration, voltage
  and slope (a rising spark line means resistance in the plug gap, lead or boot; a short or a
  long spark points at the plug or the mixture), and the coil's ringing after the spark,
  which shorted turns damp to one or two oscillations.
- Cam and crank timing from both sensors at once (crank wheel on CH1, cam sensor on CH2):
  every cam edge in crankshaft degrees after the wheel's gap, over the whole 720° cycle, and
  against the known-good angle for the engine a belt or chain that has jumped a tooth (one
  tooth is 6° on a 60−2 wheel) or a stretched chain, without opening the engine.
- Speed sensors: rpm from a Hall, optical or inductive pickup; a crankshaft trigger wheel
  (60−2, 36−1, …) is recognised from its gap, so no tooth count is needed, and an uneven
  tooth spacing (a damaged tooth, a loose sensor) is flagged.
- I²C bus health on SCL or SDA: the rise time (30–70 %) against Standard, Fast and Fast-mode
  Plus, the fall time and the low level; with the pull-up entered, the bus capacitance and
  the range of pull-ups that work for each mode.
- Power-up of one or two supply rails from a single capture as the board is switched on:
  the 10–90 % rise time, whether the rise is monotonic (a dip halfway up, from a load that
  starts too early, resets or confuses chips), the overshoot, the time to settle within 2 %,
  a rail that had not discharged before the start (no power-on reset), the levels against the
  nominal ones, and the order and delay between the two rails.
- Switch-mode converters on the switch node (a buck's or boost's switch, diode and inductor):
  the switching frequency and duty, and with the input and output voltage entered how far the
  duty is above the lossless value; continuous or discontinuous inductor current (the node then
  rings around the output, with the ring's frequency); skipped pulses and long pauses (burst
  mode, or hiccup from a short); a duty that swings slowly from pulse to pulse, the sign of an
  unstable control loop and most often of a dried-out output capacitor; and the edge spikes.
  The scope's own timing steps are taken into account, so the sampling is not taken for jitter.
- Battery internal resistance from a load step, like the testers for 18650 cells: with the
  scope rolling, a known load resistor goes on for a second or two; the instant drop (and
  rise when it goes off) gives the ohmic resistance, the further sag the chemistry's
  polarisation. A cell's resistance rises as it wears.
- Potentiometers and position sensors (a throttle or pedal sensor, a volume pot, a joystick):
  swept by hand while the scope rolls, every spot where a worn track loses the wiper is found
  with its place in the travel, so the same spot on every sweep stands out; a scratchy track
  and the end voltages (in % of the supply) too.
- Audio amplifiers, input against output with the generator's sine: the gain and phase, the
  distortion the amplifier adds (the generator's own harmonics, scaled by the gain and delay,
  are taken off), and where in the cycle it sits, which names the cause: crossover distortion
  from an output stage with too little bias, clipping, or slew-rate limiting. The DC on the
  output, which cooks a loudspeaker's voice coil, too.
- Coil saturation by the pulse test: the generator's short pulses switch the coil across a
  supply with a MOSFET, and CH1 watches the current through a shunt. The straight start of the
  ramp gives the inductance; where the ramp bends, the phone gives the currents at which L has
  fallen 20 % and by half, so you know how far a choke or transformer can be driven.
- Brushless motors (drones, RC, e-bikes, fans) spun by hand or with a drill, off their
  controller: the three line voltages of the back-EMF from two channels, the rpm and KV (with
  the magnet poles), the waveform's shape, and the balance of the windings, naming the phase
  with a shorted turn or a weak magnet.
- Mains quality through a small transformer (never on the mains itself): the frequency (to
  the millihertz with a calibrated time base), the voltage, the crest factor and the harmonics
  up to the 40th with the THD, each against the EN 50160 limits; a flat-topped wave points at
  the rectifier loads on the network.
- Light flicker from a photodiode or a small solar cell: the flicker frequency, percent
  flicker and flicker index, the IEEE 1789 risk zone (no effect, low or high risk) and the
  stroboscopic visibility measure (SVM, the EU ecodesign limit is 0.4). Finds the LED lamp
  that strobes at twice the mains frequency, or a slow PWM dimmer, before it goes above a
  desk or a lathe.
- Cable length by time-domain reflectometry: the generator's square wave through a 50 Ω
  resistor into a coax or twisted pair; the time between the launched edge and its echo
  gives the length (with the cable's velocity factor) and whether the far end is open,
  shorted or terminated, and the step height gives the cable's impedance. Finds a break in
  a buried or built-in cable without digging.

**Multimeter**
- Big reading, every function, auto range, REL, HOLD, min/max/mean/σ and a trend chart.
- Hands-free: the phone speaks the reading, or captures each settled test point
  automatically (beep, vibration and spoken value) so you can keep your eyes on the probes.
- Readings in the unit you need: Pt100 to Pt2000 and NTC temperature sensors on Ω (with the
  lead resistance taken off), 4–20 mA and 0–20 mA loops in bar, °C or any unit (square root,
  NAMUR NE43 fault bands), dBV, dBu and dBm, current clamps, shunts and any other scale, a
  one or two-point correction for a thermocouple, and °F. Statistics, trend, log, sorting and
  speech all follow.
- Event counter and stopwatch: how often, when and how long the reading was above or below a
  limit (a pump's run time, a relay that drops out), with an alarm.
- A trend over any length of time that keeps the extremes, and the time of min and max.
- Continuity alert with beep and vibration on the phone. Diode test: a tone on a short, a pip
  on a good junction.
- Logger with the phone's clock, exported as CSV. Keeps running while you use the other tabs.
- Thermocouple type (B, E, J, K, N, R, S, T) for the temperature function.
- Parts sorting: enter a nominal value and tolerance; every settled reading gets GOOD, LOW or
  HIGH by sound, voice and colour, with a running count, a histogram and Cp/Cpk.
- Resistors: the nearest E24 and E96 values with the deviation and the colour bands.
- Battery capacity test: the voltage across a known load (or the current in series) is
  integrated into mAh and Wh until the cut-off voltage.
- Optional DMM reading on top of the scope (parallel mode).

**Generator**
- Waveform, frequency (1-2-5 steps, ±1 % or typed like `1.5k`), amplitude (ZT706S) or the
  output level presets (ZT703S), duty, output.
- Arbitrary waveforms: a library (harmonics, sinc, ECG-like heartbeat, damped sine, staircase,
  noise, …), drawing one period with a finger, or taking a period of what the scope shows
  and playing it back on the generator. It also sends a serial message over and over, to test
  a UART receiver.
- Component tester: the generator drives the part through a sense resistor, both channels
  watch it, and the phone draws the V–I curve and names the part with its value (resistor,
  capacitor with series R, coil, diode or LED with its forward voltage).
- Servo and ESC tester: 1.0–2.0 ms pulses (0.8–2.2 ms) from a slider, presets or a slow
  sweep. The pulse table's width follows the repetition frequency, so the servo moves without
  an upload or a gap in the pulses, with sub-microsecond steps.
- A frequency sweep driven by the phone (log or linear, single or repeating) to look at
  filters, speakers and resonances on the scope.

**Bode / frequency response**
- Starts the meter's Bode analyser, follows its progress and plots gain and phase.
- Finds the filter type, −3 dB corners, bandwidth, roll-off and order, the RC time constant
  of a single pole, the 0 dB crossing and the phase margin. Tap the plot for a readout.
- Edits the meter's sweep setup and exports the points as CSV.
- **Phone sweep**, for firmware without a Bode analyser or when you want more: the phone
  steps the generator, picks the time base and V/div for every frequency, and measures gain
  and phase from both channels with a windowed DFT (frame ratios are averaged, so trigger
  jitter does not matter). It adds points around peaks, corners and resonances by itself.
- **Impedance curve** with the component tester's wiring (sense resistor, CH1 on the part):
  |Z| and phase against frequency, named as resistor, capacitor (C, ESR), coil (L, winding
  R), series or parallel resonance (f₀, Q), or a loudspeaker with its Thiele–Small
  parameters (Re, Fs, Zmax, Qms, Qes, Qts, Le). Enter Re from the meter's Ω range for the
  best Q values.
- Thru calibration: clip both probes to the generator once, and later sweeps divide out the
  gain and phase difference between the two channels.
- **Acoustic sweep**: the generator drives an amplifier and loudspeaker, and the phone's own
  microphone (unprocessed audio source where available) hears each tone: a near-field
  frequency response with the woofer's F3, next to its impedance curve.

**Tools**
- Guided test procedures: test points with limits as plain text (`METER VDC 4.75 5.25 | 5 V
  rail at TP1`, `SCOPE CH1 FREQ 7.9M 8.1M | Crystal`, `CHECK | LED lights`). The phone reads
  each step aloud, switches the meter, locks in the reading once it is steady, says pass or
  fail and moves on; volume keys answer or skip. Results export as CSV.
- Screenshot of the meter's screen, saved as PNG.
- File browser for the meter's screenshots, logs, waveform captures, decoder logs and Bode
  results: view, save to the phone (captures are unpacked), delete, or show a capture on the
  scope as REF.
- Settings backup and restore through the firmware's settings paths.
- Save the frame on screen as CSV, or load any waveform CSV as reference traces.
- SCPI console with an optional traffic trace.

**Everywhere**
- Floating window (picture-in-picture): keep the reading or the trace on top while a
  datasheet or schematic is open, by hand or automatically when you leave the app.
- Volume keys or a Bluetooth camera-shutter remote as hands-free buttons: run/stop and
  single on the scope, hold and capture on the meter.
- Share pictures and CSV files straight to chat, mail or Drive.
- Live view in a browser: the phone serves the trace, measurements and meter reading as a
  web page on the local network (Wi-Fi or its hotspot) for a laptop, a projector or a
  colleague. Read-only, off by default, with a random key in the address.
- Long measurements (battery test, meter log, sweep) keep running with the screen off or
  the app in the background, with their progress in a notification.

**Demo mode** simulates a ZT703S (signals, DMM, generator, Bode with a 1 kHz low-pass,
files, settings, parts on the component tester, and a filter, a woofer and other parts for
the phone sweep, an RC for the step check, 30 m of coax for the cable check, three lamps for the flicker check, an I²C clock with weak or strong pull-ups, a board switching on its 3.3 and 1.8 V rails, a 1 MHz clock with spread spectrum or jitter, a 230/12 V mains transformer, a 14-pole brushless motor, a 100 µH coil on a pulse tester, an 18650 cell under a switched load, a 12 → 5 V buck converter (steady, light load, skipping or with an oscillating loop), a throttle sensor with a worn track, an amplifier on CH2 (clean, under-biased, clipping or with DC on its output), a car battery, injectors, ignition coils, a cam and crank pair and lambda sensors for the car checks, and a UART,
CAN or LIN bus on CH2 for the decoders), so the whole app can be tried without a meter.

## Connecting

- **Bluetooth LE**: with the wireless module, turn on Bluetooth LE on the meter and search
  in the app; Android asks once for the BLE PIN shown on the meter. No cable and no Wi-Fi
  network, at a lower frame rate.
- **USB-C**: plug the meter in with an OTG cable. Android asks once for permission; the app
  also opens by itself when the meter is plugged in. The app uses the CDC (virtual COM)
  interface directly, no drivers needed.
- **Wi-Fi**: with the wireless module, join the meter's access point (`192.168.4.1`) or the
  same network (`openosc.local`); the app uses SCPI port 5025. `address:port` reaches another
  port.
- **Firmware emulator**: [tools/firmware-emulator](tools/firmware-emulator/README.md) runs the
  OpenOSC firmware's own SCPI engine on a PC with a simulated scope, DMM and generator. Connect
  to the PC's address over Wi-Fi (`10.0.2.2` from the Android emulator). CI tests the app's core
  against it.

## Install

Every push builds an APK on GitHub Actions and publishes it as the `dev-build` pre-release.
Tags `v*` make a normal release. Allow installing from your browser or file manager and open
the APK (sideloading).

### Signing

The app has its own release key, not shared with any other app. `tools/new-release-key.sh`
makes one and the value of the secret. The workflow reads:

- `KEYSTORE_SET`: base64 of `base64(keystore)|storePassword|keyAlias|keyPassword`, or
- `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

Without them the APK is signed with a throwaway debug key (it installs, but a later signed
build can't update it without uninstalling first).

Pull requests are never given the key, and a `v*` release fails if it isn't signed with it.
Keep a backup of the keystore and its passwords: without them no update can install over the app.

## Building

```
./gradlew :app:assembleRelease        # needs the Android SDK and NDK
./gradlew -p core test                # the SCPI, engine and analysis core, plain JVM
cmake -S dsp -B dsp/build-host -DOPENOSC_DSP_TESTS=ON && cmake --build dsp/build-host && ctest --test-dir dsp/build-host
```

`core/` is a plain Kotlin/JVM build (protocol, scope engine, demo instrument, analysis);
`dsp/` is the C++ library used through JNI on the phone and in the JVM tests; `app/` is the
Android UI.

## Credits

The sinc interpolation and parts of the protocol handling follow
[zoyi_gui](https://github.com/smokkelaar/zoyi_gui) (MIT). A license for this repository is
still to be chosen.
