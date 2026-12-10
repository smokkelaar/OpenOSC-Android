// SPDX-License-Identifier: GPL-3.0-or-later
// Links the OpenOSC firmware (GPL-3.0), so this tool is GPL-3.0 too; the app does not contain it.
// openosc-emulator: the OpenOSC firmware's own SCPI engine (src/scpi) on a PC, behind a simulated
// instrument (sim_backend.cpp), served over TCP as the instrument's CDC serial port serves it.
//
//   SCPI port (default 5025): one host at a time, line protocol exactly as over USB CDC.
//   Control port (default 5026): text commands that change the simulated world (signals, DMM
//   inputs, link drops, restarts). See README.md.
//
// The loop mirrors InstrumentUsb::poll: engine.poll(), then the transfer (input fed byte by byte
// while the engine takes it, one TransferBytes reply chunk out), then engine.refill(). A host that
// goes away gets engine.idle() and closeFile(), as a USB host that is gone.
#include "sim_backend.hpp"
#include "openosc/scpi/engine.hpp"
#include <algorithm>
#include <arpa/inet.h>
#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sstream>
#include <string>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>

namespace {
using Clock = std::chrono::steady_clock;
constexpr size_t TransferBytes = 512; // usb::TransferBytes: one CDC IN transfer.
volatile std::sig_atomic_t stopping = 0;

int listenOn(const char *address, int port) {
    const int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    int yes = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_port = htons(uint16_t(port));
    if (::inet_pton(AF_INET, address, &a.sin_addr) != 1 || ::bind(fd, reinterpret_cast<sockaddr *>(&a), sizeof a) < 0 || ::listen(fd, 4) < 0) {
        ::close(fd);
        return -1;
    }
    ::fcntl(fd, F_SETFL, O_NONBLOCK);
    return fd;
}
int acceptOne(int listener) {
    const int fd = ::accept(listener, nullptr, nullptr);
    if (fd < 0) return -1;
    ::fcntl(fd, F_SETFL, O_NONBLOCK);
    int yes = 1;
    ::setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof yes);
    return fd;
}
void usage() {
    std::fprintf(stderr,
        "usage: openosc-emulator [options]\n"
        "  --bind ADDR            listen address (default 0.0.0.0)\n"
        "  --port N               SCPI port (default 5025)\n"
        "  --control-port N       control port (default 5026, 0: off)\n"
        "  --bandwidth BYTES/S    reply throughput cap, as USB full speed CDC (default 900000, 0: none)\n"
        "  --transport usb|wifi   usb: a profile change (SYST:MODE) drops the link and re-enumerates (default)\n"
        "  --reenumerate-ms N     time the instrument is gone after a profile change or DROP (default 1500)\n"
        "  --drop-after-ms N      drop the link N ms after each connect (link drop test)\n"
        "  --envelope-stall-ms N  hold the main loop N ms for each WAV:ENV? (a ZT703S at 0.23.18 takes\n"
        "                         about 1055 ms; default 0)\n"
        "  --ch1 \"SPEC\" --ch2 \"SPEC\"  input signals, e.g. \"SINE 1000 1 0\" (see README)\n"
        "  --zt706s               the board is chosen at build time: OPENOSC_BOARD=706 build.sh\n"
        "  --storage DIR|none     the meter's files (MMEM): DIR stands in for /openosc (default: a new\n"
        "                         temporary folder with example files; none: no volume)\n"
        "  --trace                log commands, replies and frames to stderr\n");
}
}

int main(int argc, char **argv) {
    emu::Options options;
    std::string bind = "0.0.0.0", ch1, ch2, storage;
    int port = 5025, controlPort = 5026;
    long bandwidth = 900000, reenumerateMs = 1500, dropAfterMs = 0, envelopeStallMs = 0;
    bool usbTransport = true;
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        const auto next = [&]() -> const char * { if (i + 1 >= argc) { usage(); std::exit(2); } return argv[++i]; };
        if (a == "--bind") bind = next();
        else if (a == "--port") port = std::atoi(next());
        else if (a == "--control-port") controlPort = std::atoi(next());
        else if (a == "--bandwidth") bandwidth = std::atol(next());
        else if (a == "--transport") usbTransport = std::string(next()) != "wifi";
        else if (a == "--reenumerate-ms") reenumerateMs = std::atol(next());
        else if (a == "--drop-after-ms") dropAfterMs = std::atol(next());
        else if (a == "--envelope-stall-ms") envelopeStallMs = std::max(0L, std::atol(next()));
        else if (a == "--ch1") ch1 = next();
        else if (a == "--ch2") ch2 = next();
        else if (a == "--trace") options.trace = true;
        else if (a == "--storage") storage = next();
        else if (a == "--zt706s") { std::fprintf(stderr, "--zt706s: build with -DOPENOSC_BOARD=706\n"); return 2; }
        else { usage(); return a == "--help" || a == "-h" ? 0 : 2; }
    }
    std::signal(SIGPIPE, SIG_IGN);
    std::signal(SIGINT, [](int) { stopping = 1; });
    std::signal(SIGTERM, [](int) { stopping = 1; });

    bool seed = false;
    if (storage.empty()) {
        char folder[] = "/tmp/openosc-emulator-XXXXXX";
        if (!::mkdtemp(folder)) { std::fprintf(stderr, "--storage: cannot make a temporary folder\n"); return 1; }
        storage = folder;
        seed = true;
    }
    if (storage != "none") options.storage = storage;
    emu::SimBackend backend(options);
    if (seed && !backend.seedStorage()) { std::fprintf(stderr, "--storage: cannot write %s\n", storage.c_str()); return 1; }
    std::string error;
    if (!ch1.empty() && !emu::Signal::parse(ch1, backend.input(0), error)) { std::fprintf(stderr, "--ch1: %s\n", error.c_str()); return 2; }
    if (!ch2.empty() && !emu::Signal::parse(ch2, backend.input(1), error)) { std::fprintf(stderr, "--ch2: %s\n", error.c_str()); return 2; }
    openosc::scpi::Engine engine(backend, usbTransport ? openosc::scpi::Engine::Transport::Usb : openosc::scpi::Engine::Transport::Companion);

    const int listener = listenOn(bind.c_str(), port);
    if (listener < 0) { std::fprintf(stderr, "cannot listen on %s:%d: %s\n", bind.c_str(), port, std::strerror(errno)); return 1; }
    const int control = controlPort ? listenOn(bind.c_str(), controlPort) : -1;
    if (controlPort && control < 0) { std::fprintf(stderr, "cannot listen on %s:%d: %s\n", bind.c_str(), controlPort, std::strerror(errno)); return 1; }
    std::fprintf(stderr, "openosc-emulator %s: SCPI on %s:%d%s, control on %d, files in %s\n", backend.version(), bind.c_str(), port,
                 usbTransport ? " (USB CDC semantics)" : " (wireless semantics)", controlPort, storage.c_str());

    const auto start = Clock::now();
    const auto millis = [&] { return uint32_t(std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count()); };
    int host = -1;
    struct ControlClient { int fd; std::string input; };
    std::deque<ControlClient> controls;
    std::deque<uint8_t> input;   // Bytes the host sent that the engine has not taken yet.
    std::string pendingOut;      // A transfer the socket has not taken yet.
    std::string traceLine, commandLine;
    // A command line that asks for the envelope (WAV:ENV?, WAVeform:ENVelope?, in a compound line too).
    const auto envelope = [](std::string line) {
        for (auto &c : line) c = char(std::toupper(uint8_t(c)));
        size_t at = 0;
        while (at < line.size()) {
            size_t end = line.find(';', at);
            if (end == std::string::npos) end = line.size();
            std::string part = line.substr(at, end - at);
            part.erase(0, part.find_first_not_of(" :"));
            if (part.rfind("WAV:ENV", 0) == 0 || part.rfind("WAVEFORM:ENV", 0) == 0) return true;
            at = end + 1;
        }
        return false;
    };
    uint32_t connectedAt = 0, goneUntil = 0;
    bool wasMeterProfile = backend.meterProfileNow();
    double credit = 0;
    uint32_t lastCredit = millis();
    uint64_t bytesIn = 0, bytesOut = 0;

    const auto dropHost = [&](const char *why, uint32_t gone) {
        if (host < 0) return;
        ::close(host); host = -1;
        input.clear(); pendingOut.clear();
        engine.reset(); engine.closeFile();
        goneUntil = millis() + gone;
        std::fprintf(stderr, "[link] host dropped: %s\n", why);
    };
    const auto answer = [&](int fd, const std::string &text) { const std::string line = text + "\n"; (void)!::send(fd, line.data(), line.size(), 0); };

    while (!stopping) {
        const uint32_t now = millis();
        backend.tick(now);

        // A new host: the instrument serves one CDC host; a second one takes over (the cable moved).
        if (int fd = acceptOne(listener); fd >= 0) {
            if (int32_t(now - goneUntil) < 0) { ::close(fd); } // Still re-enumerating or restarting.
            else {
                if (host >= 0) dropHost("a new host connected", 0);
                host = fd; connectedAt = now;
                engine.reset(); engine.closeFile();
                std::fprintf(stderr, "[link] host connected\n");
            }
        }
        if (int fd = control >= 0 ? acceptOne(control) : -1; fd >= 0) { if (controls.size() < 16) { controls.push_back({fd, {}}); answer(fd, "openosc-emulator control: HELP for commands"); } else ::close(fd); }

        // Control commands.
        for (size_t i = 0; i < controls.size();) {
            char buffer[512];
            auto &client = controls[i];
            const ssize_t n = ::recv(client.fd, buffer, sizeof buffer, 0);
            if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK)) { ::close(client.fd); controls.erase(controls.begin() + long(i)); continue; }
            if (n > 0) client.input.append(buffer, size_t(n));
            size_t eol;
            while ((eol = client.input.find('\n')) != std::string::npos) {
                std::string line = client.input.substr(0, eol);
                client.input.erase(0, eol + 1);
                if (!line.empty() && line.back() == '\r') line.pop_back();
                std::istringstream in(line);
                std::string word; in >> word;
                for (auto &c : word) c = char(std::toupper(uint8_t(c)));
                std::string rest; std::getline(in, rest);
                const auto fd = client.fd;
                if (word == "HELP") answer(fd, "CH1 <spec> | CH2 <spec> | DMM <VDC|VAC|HZ|OHM|F|ADC|AAC|DIODE> <value> | DMM OPEN|CLOSED | "
                                               "DROP [ms] | RESTART [ms] | STATUS | STATS | QUIT");
                else if (word == "CH1" || word == "CH2") {
                    std::string e;
                    if (emu::Signal::parse(rest, backend.input(word == "CH2"), e)) answer(fd, "OK " + backend.input(word == "CH2").describe());
                    else answer(fd, "ERR " + e);
                } else if (word == "DMM") {
                    std::istringstream r(rest); std::string what; double value = 0; r >> what;
                    for (auto &c : what) c = char(std::toupper(uint8_t(c)));
                    auto &m = backend.meterInputs();
                    if (what == "OPEN" || what == "CLOSED") { m.open = what == "OPEN"; answer(fd, "OK"); }
                    else if (!(r >> value)) answer(fd, "ERR DMM needs a value");
                    else if (what == "VDC") { m.voltsDc = value; answer(fd, "OK"); }
                    else if (what == "VAC") { m.voltsAc = value; answer(fd, "OK"); }
                    else if (what == "HZ") { m.hertzAc = value; answer(fd, "OK"); }
                    else if (what == "OHM") { m.ohms = value; m.open = false; answer(fd, "OK"); }
                    else if (what == "F") { m.farads = value; answer(fd, "OK"); }
                    else if (what == "ADC") { m.ampsDc = value; answer(fd, "OK"); }
                    else if (what == "AAC") { m.ampsAc = value; answer(fd, "OK"); }
                    else if (what == "DIODE") { m.diodeVolts = value; answer(fd, "OK"); }
                    else if (what == "NOISE") { m.noise = value; answer(fd, "OK"); }
                    else answer(fd, "ERR unknown DMM input " + what);
                } else if (word == "DROP") { // The cable pulled for a while: the host sees the port vanish.
                    const long ms = rest.empty() ? reenumerateMs : std::atol(rest.c_str());
                    dropHost("DROP from the control port", uint32_t(ms)); answer(fd, "OK");
                } else if (word == "RESTART") { // A watchdog reset or a brown-out: every setting goes back.
                    const long ms = rest.empty() ? 2500 : std::atol(rest.c_str());
                    dropHost("RESTART from the control port", uint32_t(ms));
                    backend.restart(); wasMeterProfile = backend.meterProfileNow(); answer(fd, "OK");
                } else if (word == "STATUS") answer(fd, backend.status() + (host >= 0 ? " | host connected" : " | no host"));
                else if (word == "STATS") answer(fd, "bytes in " + std::to_string(bytesIn) + " out " + std::to_string(bytesOut));
                else if (word == "QUIT") stopping = 1;
                else if (!word.empty()) answer(fd, "ERR unknown command " + word);
            }
            ++i;
        }

        // A profile change re-enumerates USB: the host's port goes and comes back as the other device.
        const bool meterProfile = backend.meterProfileNow();
        if (meterProfile != wasMeterProfile) {
            wasMeterProfile = meterProfile;
            if (usbTransport && host >= 0) {
                // The engine answers what it already queued before the device leaves the bus.
                while (engine.available() && host >= 0) {
                    uint8_t chunk[TransferBytes];
                    const size_t n = engine.read(chunk, sizeof chunk);
                    if (!n) break;
                    (void)!::send(host, chunk, n, 0);
                }
                dropHost(meterProfile ? "re-enumerating as the DMM (SYST:MODE)" : "re-enumerating as the scope (SYST:MODE)", uint32_t(reenumerateMs));
            }
        }
        if (host >= 0 && dropAfterMs > 0 && uint32_t(now - connectedAt) >= uint32_t(dropAfterMs)) dropHost("--drop-after-ms", uint32_t(reenumerateMs));

        if (host < 0) { engine.idle(now); engine.closeFile(); }
        else {
            engine.poll(now);
            // Receive into the host's FIFO; the engine takes bytes while it can (NAK otherwise).
            char buffer[4096];
            const ssize_t n = ::recv(host, buffer, sizeof buffer, 0);
            if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK)) { dropHost("the host closed the connection", 0); continue; }
            if (n > 0) { input.insert(input.end(), buffer, buffer + n); bytesIn += uint64_t(n); }
            bool stall = false;
            while (!input.empty() && engine.feed(input.front(), now)) {
                const char c = char(input.front());
                if (options.trace) { if (c == '\n') { std::fprintf(stderr, "> %s\n", traceLine.c_str()); traceLine.clear(); } else if (c != '\r' && traceLine.size() < 200) traceLine += c; }
                if (envelopeStallMs) {
                    if (c == '\n') { stall = stall || envelope(commandLine); commandLine.clear(); }
                    else if (c != '\r' && commandLine.size() < 256) commandLine += c;
                }
                input.pop_front();
            }
            // The firmware computes the envelope in its main loop: nothing else runs meanwhile (USB, capture, DMM).
            if (stall) std::this_thread::sleep_for(std::chrono::milliseconds(envelopeStallMs));
            // One transfer a pass, within the bandwidth's credit.
            const uint32_t t = millis();
            credit = bandwidth ? std::min<double>(credit + double(t - lastCredit) * double(bandwidth) / 1000.0, 4.0 * TransferBytes) : 1e12;
            lastCredit = t;
            if (pendingOut.empty() && engine.available() && credit >= TransferBytes) {
                uint8_t chunk[TransferBytes];
                const size_t count = engine.read(chunk, sizeof chunk);
                pendingOut.assign(reinterpret_cast<char *>(chunk), count);
                credit -= double(count);
                if (options.trace && count && count < 200 && chunk[0] != '#') std::fprintf(stderr, "< %.*s", int(count), reinterpret_cast<char *>(chunk));
            }
            if (!pendingOut.empty()) {
                const ssize_t sent = ::send(host, pendingOut.data(), pendingOut.size(), 0);
                if (sent > 0) { pendingOut.erase(0, size_t(sent)); bytesOut += uint64_t(sent); }
                else if (sent < 0 && errno != EAGAIN && errno != EWOULDBLOCK) { dropHost("send failed", 0); continue; }
            }
            engine.refill();
        }
        // The firmware's main loop runs about every few hundred microseconds while USB is busy.
        pollfd fds[2] = {{listener, POLLIN, 0}, {host, POLLIN, 0}};
        ::poll(fds, host >= 0 ? 2 : 1, (host >= 0 && (engine.available() || !pendingOut.empty())) ? 0 : 1);
        if (host >= 0 && (engine.available() || !pendingOut.empty())) std::this_thread::sleep_for(std::chrono::microseconds(200));
    }
    if (host >= 0) ::close(host);
    for (auto &c : controls) ::close(c.fd);
    ::close(listener);
    if (control >= 0) ::close(control);
    return 0;
}
