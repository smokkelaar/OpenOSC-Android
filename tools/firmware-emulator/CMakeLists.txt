# SPDX-License-Identifier: GPL-3.0-or-later
# The OpenOSC firmware's SCPI engine built for the PC, behind a simulated instrument.
#   cmake -S tools/firmware-emulator -B build/emulator -DOPENOSC_FIRMWARE=/path/to/openosc
#   cmake --build build/emulator
cmake_minimum_required(VERSION 3.16)
project(openosc_emulator CXX)

set(OPENOSC_FIRMWARE "" CACHE PATH "A checkout of the OpenOSC firmware (github.com/smokkelaar/openosc)")
set(OPENOSC_BOARD 703 CACHE STRING "703 (ZT703S) or 706 (ZT706S)")
if(NOT OPENOSC_FIRMWARE OR NOT EXISTS "${OPENOSC_FIRMWARE}/src/scpi/engine.cpp")
  message(FATAL_ERROR "Set OPENOSC_FIRMWARE to a firmware checkout (tools/firmware-emulator/build.sh fetches the pinned one)")
endif()
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_EXTENSIONS ON) # gnu++17, as the firmware builds
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE RelWithDebInfo)
endif()

file(READ "${OPENOSC_FIRMWARE}/VERSION" FIRMWARE_VERSION)
string(STRIP "${FIRMWARE_VERSION}" FIRMWARE_VERSION)

# The engine and exactly what it links against on the host (no HAL, no UI, no USB stack).
file(GLOB SCPI_SOURCES "${OPENOSC_FIRMWARE}/src/scpi/*.cpp")
set(FIRMWARE_SOURCES
  ${SCPI_SOURCES}
  src/data/decimal.cpp src/data/fixed_decimal.cpp src/data/units.cpp src/decode/settings.cpp
  src/measurement/dmm/function.cpp src/measurement/dmm/ranges.cpp src/measurement/dmm/thermocouple.cpp
  src/measurement/dmm/decoder.cpp src/measurement/dmm/packet.cpp
  src/generator/waveform.cpp src/generator/module_wave.cpp src/generator/frame_codec.cpp src/ui/scope/screen_readouts.cpp
  src/acquisition/signal_band.cpp src/acquisition/measurements.cpp src/acquisition/frame.cpp
  src/acquisition/record_readouts.cpp src/acquisition/trigger_settings.cpp src/acquisition/analysis.cpp
  src/acquisition/record_moments.cpp src/acquisition/tone_estimate.cpp
  src/platform/timer_plan.cpp src/dsp/sample_moments.cpp
  # SYSTem:SET through the firmware's own settings paths and settings.json parser.
  src/settings/setting_paths.cpp src/settings/preferences_json.cpp src/settings/json_workspace.cpp
  src/settings/json_input.cpp src/settings/instrument_json.cpp src/settings/instrument_preferences.cpp
  src/settings/meter_appearance.cpp src/settings/color_value.cpp src/settings/scope_appearance.cpp
  src/settings/scope_appearance_json.cpp src/i18n/catalog.cpp src/i18n/text.cpp src/i18n/utf8.cpp
  # DISP:DATA?: the firmware's BMP header.
  src/screenshot/bmp.cpp
  # Analyze > Bode: the sweep, its analysis and mailbox, the menu rows' server and their formats.
  src/acquisition/bode.cpp src/acquisition/bode_analysis.cpp src/acquisition/mailbox.cpp
  src/application/menu_rows.cpp src/ui/editors/property_list.cpp src/ui/scope/format.cpp)
list(TRANSFORM FIRMWARE_SOURCES PREPEND "${OPENOSC_FIRMWARE}/" REGEX "^src/")
list(REMOVE_DUPLICATES FIRMWARE_SOURCES)

add_executable(openosc-emulator main.cpp sim_backend.cpp sim_bode.cpp ${FIRMWARE_SOURCES})
target_include_directories(openosc-emulator PRIVATE "${OPENOSC_FIRMWARE}/include" "${OPENOSC_FIRMWARE}/vendor/arduinojson/src")
target_compile_definitions(openosc-emulator PRIVATE OPENOSC_BOARD=${OPENOSC_BOARD} OPENOSC_VERSION="${FIRMWARE_VERSION}-emu")
find_package(Threads REQUIRED)
target_link_libraries(openosc-emulator PRIVATE Threads::Threads)
