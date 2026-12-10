# Contributing

## Help verify the app on real hardware

The app has many features, but so far it has only been tested in demo mode (a simulated
ZT703S). Every feature has a **Verify:** issue with what to test, the steps, the expected
result, the gear you need and the evidence that closes it. Pick one that matches what you
have on your bench.

### Find something you can test

Filter the issues by labels. Combine several to narrow down, for example:

- [Everything that still needs testing](https://github.com/smokkelaar/openosc-android/issues?q=is%3Aissue+is%3Aopen+label%3Astatus%3Aneeds-verification)
- [Good first tests](https://github.com/smokkelaar/openosc-android/issues?q=is%3Aissue+is%3Aopen+label%3Agood-first-test): only the meter, a phone and the probes
- [Car checks](https://github.com/smokkelaar/openosc-android/issues?q=is%3Aissue+is%3Aopen+label%3Agear%3Acar)
- ZT706S owners: `is:open label:status:needs-verification label:device:zt706s`

| Prefix | Meaning | Examples |
| --- | --- | --- |
| `status:` | Where the feature stands | `needs-verification`, `verified`, `failed` |
| `device:` | Meter it can be verified with | `zt703s`, `zt706s`, `wireless-module` |
| `android:` | Android versions we want reports from | `any`, `8-9`, `10-11`, `12-13`, `14-15`, `16` |
| `phone:` | Phone features needed | `usb-otg`, `bluetooth-le`, `wifi`, `microphone` |
| `gear:` | Test gear needed | `probes`, `x10-probe`, `power-supply`, `mcu-board`, `components`, `car`, `can-bus`, `speaker`, `led-lamp`, `servo`, `i2c-device`, `battery`, `transformer`, `bldc-motor`, `pulse-tester`, `reference-clock`, `dc-dc-converter`, ... |
| `area:` | Part of the app | `scope`, `meter`, `generator`, `bode`, `checks`, `car`, `decoders`, `tools`, `connection` |
| `good-first-test` | Needs nothing beyond the meter, a phone and the probes | |
| `safety:high-voltage` | Mains or more than 60 V DC: only with the right experience and isolation | |

### Report

1. Install the latest APK from the `dev-build` release (see the README).
2. Follow the steps in the issue.
3. Post a comment on the issue with the result, your meter, firmware, phone, Android version,
   connection and the evidence the issue asks for, or open a
   [Hardware verification report](https://github.com/smokkelaar/openosc-android/issues/new?template=verification-report.yml).
4. When something does not work, turn on **Tools → SCPI console → Trace all traffic**,
   repeat, and attach the log.

A maintainer closes the issue with `status:verified` once the expected result is confirmed
with evidence, or labels it `status:failed` and fixes it. Issues that ask for several Android
versions stay open until each listed version has a report; the covered `android:` labels are
removed as reports come in.

Safety: you work on live circuits at your own risk. Never connect the meter's ground to mains
without isolation, and respect the probe and meter ratings.
