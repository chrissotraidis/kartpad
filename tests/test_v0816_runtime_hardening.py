"""Regression tests for v0.8.16 runtime hardening:
1. SIGPIPE protection on dropped/reset WFC TCP sockets across all four runtimes.
2. Live 4:3 <-> 16:9 / Fill Screen SystemManager->mIsWide sync (#625) and Android startup aspect parity.
3. Apple runtime parity for guest thread-exit reschedule + stack-leak fix and idle-sleep deadline (#554).
"""
from __future__ import annotations

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
ALL_RUNTIMES = ("android", "ios", "macos", "tvos")
APPLE_RUNTIMES = ("ios", "macos", "tvos")


class V0816RuntimeHardeningTests(unittest.TestCase):
    def test_all_runtimes_protect_raw_sockets_against_sigpipe(self) -> None:
        for target in ALL_RUNTIMES:
            core = (ROOT / f"vendor/runtimes/{target}/runtime/src/hle/net/network_core.cpp").read_text()
            sock = (ROOT / f"vendor/runtimes/{target}/runtime/src/hle/net/network_socket.cpp").read_text()
            self.assertIn("std::signal(SIGPIPE, SIG_IGN);", core, f"{target} EnsureSocketRuntime must ignore SIGPIPE")
            self.assertIn("SO_NOSIGPIPE", core, f"{target} ConfigureNativeSocket must set SO_NOSIGPIPE on Darwin")
            self.assertIn("ConfigureNativeSocket(native, socket.type);", core, f"{target} ReconnectWiiSocket must configure socket")
            self.assertIn("ConfigureNativeSocket(native, type);", core, f"{target} AddWiiSocket must configure socket")
            self.assertIn("MSG_NOSIGNAL", sock, f"{target} IOCTLV_SO_SENDTO must pass MSG_NOSIGNAL when available")
        app_delegate = (ROOT / "apple/ios/KartPadAppDelegate.mm").read_text()
        self.assertIn("signal(SIGPIPE, SIG_IGN);", app_delegate)

    def test_all_runtimes_sync_system_manager_is_wide_for_live_aspect_switches(self) -> None:
        for target in ALL_RUNTIMES:
            aspect = (ROOT / f"vendor/runtimes/{target}/runtime/src/dynamic_aspect.cpp").read_text()
            self.assertIn("kSystemManagerIsWideOffset = 0x58u;", aspect, f"{target} missing SystemManager->mIsWide offset")
            self.assertIn("g_lastEggWidescreen", aspect, f"{target} must invalidate cache when 4:3 <-> 16:9 toggles")
            self.assertIn("Memory::Write32(systemManager + kSystemManagerIsWideOffset, desiredWide);", aspect)

    def test_android_sc_and_main_read_published_display_settings_on_startup(self) -> None:
        sc = (ROOT / "vendor/runtimes/android/runtime/src/hle/sc.cpp").read_text()
        main = (ROOT / "vendor/runtimes/android/runtime/src/main.cpp").read_text()
        self.assertIn("kartpad::android::PeekDisplaySettings(&settings)", sc)
        self.assertIn("kartpad::android::PeekDisplaySettings(&androidSettings)", main)
        self.assertIn("#if (defined(__APPLE__) && TARGET_OS_IOS) || defined(__ANDROID__)", main)

    def test_apple_runtimes_port_thread_exit_reschedule_and_idle_sleep_deadline(self) -> None:
        for target in APPLE_RUNTIMES:
            fiber = (ROOT / f"vendor/runtimes/{target}/runtime/src/fiber_manager.cpp").read_text()
            os_sleep = (ROOT / f"vendor/runtimes/{target}/runtime/src/hle/os/os_sleep.cpp").read_text()
            vi = (ROOT / f"vendor/runtimes/{target}/runtime/src/hle/vi.cpp").read_text()
            self.assertIn("OSExitThread_HLE_801aa0f0(cpu);", fiber, f"{target} must exit returned threads via OSExitThread")
            self.assertIn("stillRunning.push_back(f);", fiber, f"{target} must not leak exiting thread's 1 MiB stack")
            self.assertIn("bool OS_HLE_NextSleepTimerDeadline(", os_sleep, f"{target} missing OS_HLE_NextSleepTimerDeadline")
            self.assertIn("OS_HLE_NextSleepTimerDeadline(&sleeper)", vi, f"{target} idle loop must wake on OSSleepTicks deadline")

    def test_translator_build_disables_nuget_audit_warning_as_error(self) -> None:
        pipeline = (ROOT / "builder/kartpad_builder/pipeline.py").read_text()
        self.assertIn('"-p:NuGetAudit=false"', pipeline)

    def test_android_runtime_settings_peek_is_non_consuming(self) -> None:
        compiler = shutil.which("clang++") or shutil.which("c++")
        if not compiler:
            self.skipTest("C++ compiler unavailable")
        with tempfile.TemporaryDirectory(prefix="kartpad-rtsettings-") as tmp:
            driver = Path(tmp) / "test_runtime_settings.cpp"
            exe = Path(tmp) / "test_runtime_settings"
            driver.write_text(
                '#include "kartpad/android/runtime_settings.hpp"\n'
                "#include <cassert>\n"
                "namespace kartpad::android { bool PeekDisplaySettings(DisplaySettings* settings) noexcept; }\n"
                "int main() {\n"
                "  kartpad::android::DisplaySettings s{};\n"
                "  assert(!kartpad::android::PeekDisplaySettings(&s));\n"
                "  assert(!kartpad::android::ConsumeDisplaySettings(&s));\n"
                "  kartpad::android::PublishDisplaySettings({false, 2, 1, 1.5f});\n"
                "  assert(kartpad::android::PeekDisplaySettings(&s));\n"
                "  assert(!s.show_fps && s.fps_size == 2 && s.aspect_mode == 1 && s.resolution_scale == 1.5f);\n"
                "  // Peek must not clear pending state for Consume.\n"
                "  kartpad::android::DisplaySettings consumed{};\n"
                "  assert(kartpad::android::ConsumeDisplaySettings(&consumed));\n"
                "  assert(consumed.aspect_mode == 1 && consumed.resolution_scale == 1.5f);\n"
                "  // After Consume clears pending, Peek still returns the latest snapshot.\n"
                "  assert(!kartpad::android::ConsumeDisplaySettings(&consumed));\n"
                "  kartpad::android::DisplaySettings after{};\n"
                "  assert(kartpad::android::PeekDisplaySettings(&after));\n"
                "  assert(after.aspect_mode == 1 && after.resolution_scale == 1.5f);\n"
                "  return 0;\n"
                "}\n"
            )
            subprocess.run(
                [
                    compiler, "-std=c++20", "-Wall", "-Wextra", "-Werror",
                    f"-I{ROOT / 'runtime/include'}",
                    str(ROOT / "runtime/src/android/runtime_settings.cpp"),
                    str(driver), "-o", str(exe),
                ],
                check=True,
            )
            subprocess.run([str(exe)], check=True)

    def test_nosigpipe_socket_survives_peer_reset_without_sigpipe_termination(self) -> None:
        compiler = shutil.which("clang++") or shutil.which("c++")
        if not compiler:
            self.skipTest("C++ compiler unavailable")
        with tempfile.TemporaryDirectory(prefix="kartpad-sigpipe-") as tmp:
            driver = Path(tmp) / "test_sigpipe.cpp"
            exe = Path(tmp) / "test_sigpipe"
            driver.write_text(
                "#include <arpa/inet.h>\n"
                "#include <cassert>\n"
                "#include <cerrno>\n"
                "#include <cstring>\n"
                "#include <netinet/in.h>\n"
                "#include <sys/socket.h>\n"
                "#include <unistd.h>\n"
                "int main() {\n"
                "  // Leave SIGPIPE at SIG_DFL to prove per-socket SO_NOSIGPIPE / MSG_NOSIGNAL alone prevents termination.\n"
                "  int listener = ::socket(AF_INET, SOCK_STREAM, 0);\n"
                "  assert(listener >= 0);\n"
                "  sockaddr_in addr{};\n"
                "  addr.sin_family = AF_INET;\n"
                "  addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);\n"
                "  addr.sin_port = 0;\n"
                "  assert(::bind(listener, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);\n"
                "  socklen_t len = sizeof(addr);\n"
                "  assert(::getsockname(listener, reinterpret_cast<sockaddr*>(&addr), &len) == 0);\n"
                "  assert(::listen(listener, 1) == 0);\n"
                "  int client = ::socket(AF_INET, SOCK_STREAM, 0);\n"
                "  assert(client >= 0);\n"
                "#ifdef SO_NOSIGPIPE\n"
                "  int noSigPipe = 1;\n"
                "  assert(::setsockopt(client, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, sizeof(noSigPipe)) == 0);\n"
                "#endif\n"
                "  assert(::connect(client, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);\n"
                "  int server = ::accept(listener, nullptr, nullptr);\n"
                "  assert(server >= 0);\n"
                "  linger rst{1, 0};\n"
                "  (void)::setsockopt(server, SOL_SOCKET, SO_LINGER, &rst, sizeof(rst));\n"
                "  ::close(server);\n"
                "  int sendFlags = 0;\n"
                "#ifdef MSG_NOSIGNAL\n"
                "  sendFlags |= MSG_NOSIGNAL;\n"
                "#endif\n"
                "  const char payload[] = \"\\\\login\\\\final\\\\\";\n"
                "  int lastErr = 0;\n"
                "  for (int i = 0; i < 8; ++i) {\n"
                "    ssize_t r = ::sendto(client, payload, sizeof(payload) - 1, sendFlags, nullptr, 0);\n"
                "    if (r < 0) { lastErr = errno; break; }\n"
                "    ::usleep(10000);\n"
                "  }\n"
                "  ::close(client);\n"
                "  ::close(listener);\n"
                "  assert(lastErr == EPIPE || lastErr == ECONNRESET);\n"
                "  return 0;\n"
                "}\n"
            )
            subprocess.run([compiler, "-std=c++20", "-Wall", "-Wextra", "-Werror", str(driver), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)


if __name__ == "__main__":
    unittest.main()
