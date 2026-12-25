"""Permanent regression tests for KartPad v0.8.16 security, concurrency, and parity fixes."""
from __future__ import annotations

import hashlib
import json
import os
import shlex
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "builder"))


class MarathonRegressionTests(unittest.TestCase):
    def test_ipa_audit_rejects_mixed_case_signing_artifacts(self) -> None:
        audit_script = ROOT / "scripts/audit-public-unsigned-ipa.py"
        for bad_entry in (
            "Payload/KartPad.app/_CodeSignature/CodeResources",
            "Payload/KartPad.app/_CODESIGNATURE/CodeResources",
            "Payload/KartPad.app/_codesignature/CodeResources",
            "Payload/KartPad.app/embedded.mobileprovision",
            "Payload/KartPad.app/EMBEDDED.MOBILEPROVISION",
            "Payload/KartPad.app/Embedded.MobileProvision",
        ):
            with self.subTest(entry=bad_entry):
                with tempfile.TemporaryDirectory() as tmp:
                    ipa = Path(tmp) / "unsigned.ipa"
                    with zipfile.ZipFile(ipa, "w") as zf:
                        zf.writestr("Payload/KartPad.app/Info.plist", b"<plist/>")
                        zf.writestr(bad_entry, b"signed")
                    proc = subprocess.run(
                        [sys.executable, str(audit_script), str(ipa)],
                        capture_output=True,
                        text=True,
                    )
                    self.assertNotEqual(
                        proc.returncode,
                        0,
                        f"audit-public-unsigned-ipa.py must reject {bad_entry}",
                    )

    def test_retro_rewind_extract_archive_rejects_traversal_and_symlinks(self) -> None:
        from kartpad_builder import retro_rewind

        code_bytes = b"PULS"
        xml_bytes = b"<wiidisc/>"

        def make_config(zip_path: Path) -> dict:
            data = zip_path.read_bytes()
            return {
                "root": "RetroRewind6",
                "version": "6.14.3",
                "archive": {
                    "bytes": len(data),
                    "sha256": hashlib.sha256(data).hexdigest(),
                    "maximumExpandedBytes": 1024 * 1024,
                },
                "codePul": {
                    "path": "Binaries/Code.pul",
                    "bytes": len(code_bytes),
                    "sha256": hashlib.sha256(code_bytes).hexdigest(),
                },
                "riivolutionXml": {
                    "path": "riivolution/RetroRewind6.xml",
                    "bytes": len(xml_bytes),
                    "sha256": hashlib.sha256(xml_bytes).hexdigest(),
                },
            }

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # 1. Zip Slip traversal
            traversal_zip = root / "traversal.zip"
            with zipfile.ZipFile(traversal_zip, "w") as zf:
                zf.writestr("../../escape.txt", b"escape")
            with self.assertRaises(Exception):
                retro_rewind.extract_archive(traversal_zip, root / "out1", make_config(traversal_zip))
            self.assertFalse((root / "escape.txt").exists())

            # 2. Symlink entry
            symlink_zip = root / "symlink.zip"
            with zipfile.ZipFile(symlink_zip, "w") as zf:
                info = zipfile.ZipInfo("RetroRewind6/link.txt")
                info.external_attr = 0o120777 << 16
                zf.writestr(info, "/etc/passwd")
            with self.assertRaises(Exception):
                retro_rewind.extract_archive(symlink_zip, root / "out2", make_config(symlink_zip))

            # 3. Corrupted destination recovery (regular file at destination path)
            valid_zip = root / "valid.zip"
            with zipfile.ZipFile(valid_zip, "w") as zf:
                zf.writestr("RetroRewind6/version.txt", b"6.14.3")
                zf.writestr("RetroRewind6/Binaries/Code.pul", code_bytes)
                zf.writestr("RetroRewind6/riivolution/RetroRewind6.xml", xml_bytes)
            dest = root / "out3"
            dest.write_text("corrupted-not-a-dir")
            retro_rewind.extract_archive(valid_zip, dest, make_config(valid_zip))
            self.assertTrue(dest.is_dir())
            self.assertEqual((dest / "version.txt").read_bytes(), b"6.14.3")

    def test_check_game_pack_state_nm_and_cxxfilt_guards(self) -> None:
        script = (ROOT / "scripts/check-game-pack-state.py").read_text()
        self.assertIn("cxxfilt", script)
        self.assertIn("returncode", script)

    def test_retro_rewind_profile_version_present(self) -> None:
        profile = json.loads((ROOT / "builder/profiles/mkwii-rmcp01-rev0.json").read_text())
        rr_version = profile["retroRewind"]["version"]
        self.assertRegex(rr_version, r"^\d+\.\d+\.\d+$")

    def test_cross_runtime_security_concurrency_and_perf_contracts(self) -> None:
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform

                # 1. InterpolationWorkerPool m_jobActive race/UAF fix
                interp = (base / "aurora-main/lib/gx/frame_interpolation.cpp").read_text()
                self.assertIn("m_jobActive", interp)

                # 2. Anchored WFC domain matching + NAS overflow guard
                ssl = (base / "runtime/src/hle/net/network_ssl.cpp").read_text()
                self.assertIn("HasWfcDomainSuffix", ssl)
                self.assertNotIn('lower.find("nintendowifi.net")', ssl)
                self.assertIn("numeric_limits<size_t>::max()", ssl)

                # 3. DVD 0-byte .silent read support + host retry + RequireCompleteDiscFiles
                dvd = (base / "runtime/src/hle/storage/dvd.cpp").read_text()
                self.assertIn("ReadDvdHostWithRetry", dvd)
                self.assertIn("RequireCompleteDiscFiles", dvd)

                # 4. VI precision-sleep spin-window fix + pause hint + #390 s_copiedSinceBlack
                vi = (base / "runtime/src/hle/vi.cpp").read_text()
                self.assertIn("shouldSleepFirst", vi)
                self.assertIn("s_copiedSinceBlack", vi)
                self.assertIn('asm volatile("yield"', vi)

                # 5. KPAD mapped-scancode scan (no 512-entry SDL_SCANCODE_COUNT poll loop)
                kpad = (base / "runtime/src/hle/input/kpad.cpp").read_text()
                self.assertNotIn("for (int code = 0; code < SDL_SCANCODE_COUNT; ++code)", kpad)
                self.assertIn("LogInputSamplesEnabled", kpad)

                # 6. Audio backend bswap32 conversion outside m_mutex
                audio = (base / "runtime/src/audio_backend.cpp").read_text()
                self.assertIn("ConvertWiiAiStereoBE16ToLE16", audio)
                self.assertIn("__builtin_bswap32", audio)

                # 7. OS scheduler & message queue non-switchable livelock guards
                os_msg = (base / "runtime/src/hle/os/os_message.cpp").read_text()
                os_sched = (base / "runtime/src/hle/os/os_scheduler.cpp").read_text()
                self.assertIn("kSchedulerIdleFlagAddr", os_msg)
                self.assertIn("kSchedulerIdleFlagAddr", os_sched)

                # 8. Fiber manager interrupt enable + pending delete fast-path
                fiber = (base / "runtime/src/fiber_manager.cpp").read_text()
                self.assertIn("s_hasPendingFiberDeletes", fiber)
                self.assertIn("OS__RestoreInterrupts_801a65d4(1)", fiber)

    def test_ios_tvos_cold_boot_settings_and_audio_recovery_contracts(self) -> None:
        for platform in ("ios", "tvos"):
            with self.subTest(platform=platform):
                main_cpp = (ROOT / "vendor/runtimes" / platform / "runtime/src/main.cpp").read_text()
                init_idx = main_cpp.index("settings_overlay::InitializeRuntimeSettings();")
                host_idx = main_cpp.index("KartPadMobileRuntimeHostInstall(auroraInfo.window);")
                self.assertLess(
                    init_idx,
                    host_idx,
                    f"{platform}: InitializeRuntimeSettings() must run before KartPadMobileRuntimeHostInstall()",
                )
                audio = (ROOT / "vendor/runtimes" / platform / "runtime/src/audio_backend.cpp").read_text()
                self.assertIn('extern "C" void KartPadIosAudioHandleInterruption(int began)', audio)
                self.assertIn('extern "C" void KartPadIosAudioHandleRouteChange(void)', audio)

        tvos_kpad = (ROOT / "vendor/runtimes/tvos/runtime/src/hle/input/kpad.cpp").read_text()
        self.assertIn("g_iosUnifiedCarryButtons", tvos_kpad)

        overlay_host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("AVAudioSessionInterruptionNotification", overlay_host)
        self.assertIn("AVAudioSessionRouteChangeNotification", overlay_host)
        self.assertIn("KartPadIosAudioHandleInterruption", overlay_host)

    def test_android_security_and_selfcheck_contracts(self) -> None:
        activity = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadLaunchActivity.kt").read_text()
        self.assertIn("RECEIVER_NOT_EXPORTED", activity)
        self.assertIn("isTrustedInstallerConfirmIntent", activity)
        self.assertIn("activeUpdateSessionId", activity)

        gpu_settings = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadGpuDriverSettings.kt").read_text()
        self.assertIn("isSafeFolderName", gpu_settings)
        self.assertIn("selected-driver", gpu_settings)

        diag_export = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadDiagnosticExport.kt").read_text()
        self.assertIn("redactPaths", diag_export)

        selfcheck = (ROOT / "vendor/runtimes/android/aurora-main/lib/gfx/kartpad_selfcheck.cpp").read_text()
        self.assertIn("MappingStaleTime", selfcheck)
        self.assertIn("need_geometry_diag", selfcheck)
        self.assertIn("diag_nocull=", selfcheck)
        self.assertIn("diag_firstbone=", selfcheck)
        self.assertIn("diag_smallubo=", selfcheck)
        self.assertIn("cpu_bounds=", selfcheck)

        rr_ios = (ROOT / "apple/ios/KartPadRetroRewindInstaller.mm").read_text()
        self.assertIn("KartPadIsValidModId", rr_ios)
        self.assertIn("mz_zip_attrib_is_symlink", rr_ios)
        self.assertIn("KartPadStreamZipEntryToFile", rr_ios)

    def test_android_release_version_uri_hardening_in_jvm(self) -> None:
        java_src = ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadReleaseVersion.java"
        harness = r"""
package dev.kartpad.android;
public class ReleaseVersionCheck {
    private static void mustReject(String url) {
        if (KartPadReleaseVersion.isReleasePage(url)) {
            throw new AssertionError("Expected rejection for: " + url);
        }
    }
    private static void mustAccept(String url) {
        if (!KartPadReleaseVersion.isReleasePage(url)) {
            throw new AssertionError("Expected acceptance for: " + url);
        }
    }
    public static void main(String[] args) {
        mustAccept("https://github.com/chrissotraidis/kartpad/releases/tag/v0.8.16");
        mustReject("http://github.com/chrissotraidis/kartpad/releases/tag/v0.8.16");
        mustReject("https://github.com:443/chrissotraidis/kartpad/releases/tag/v0.8.16");
        mustReject("https://user@github.com/chrissotraidis/kartpad/releases/tag/v0.8.16");
        mustReject("https://github.com/chrissotraidis/kartpad/releases/tag/v0.8.16?foo=bar");
        mustReject("https://github.com/chrissotraidis/kartpad/releases/tag/v0.8.16#frag");
        mustReject("https://github.com/chrissotraidis/kartpad/releases/../../evil");
        mustReject("https://github.com/chrissotraidis/kartpad/releases/%2e%2e/evil");
        mustReject("https://github.com/chrissotraidis/kartpad/releases/%2f/evil");
        mustReject("https://github.com/chrissotraidis/kartpad/releases/%5c/evil");
        mustReject("https://evil-github.com/chrissotraidis/kartpad/releases/tag/v0.8.16");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pkg = tmp_path / "dev/kartpad/android"
            pkg.mkdir(parents=True)
            (pkg / "ReleaseVersionCheck.java").write_text(harness)
            subprocess.run(
                ["javac", "-d", str(tmp_path), str(java_src), str(pkg / "ReleaseVersionCheck.java")],
                check=True,
                capture_output=True,
                text=True,
            )
            subprocess.run(
                ["java", "-cp", str(tmp_path), "dev.kartpad.android.ReleaseVersionCheck"],
                check=True,
                capture_output=True,
                text=True,
            )

    def test_adversarial_review_fixes_across_runtimes_and_apps(self) -> None:
        # 1. Aurora Classic: diagSmallUbo stride/offset fix + out-of-lock readback buffer release + sRGB sentinel
        cp = (ROOT / "vendor/runtimes/android/aurora-main/lib/gx/command_processor.cpp").read_text()
        self.assertIn("smallUboConfig.shaderConfig.vtxStride = static_cast<u8>(vtxSize - 1u);", cp)
        self.assertIn("--smallUboConfig.shaderConfig.attrs[a].offset;", cp)

        sc = (ROOT / "vendor/runtimes/android/aurora-main/lib/gfx/kartpad_selfcheck.cpp").read_text()
        self.assertIn("wgpu::Buffer buffersToRelease[MaxDraws];", sc)
        self.assertIn("encodeChannel(SentinelR)", sc)

        # 2. Aurora Beta: bind_pipeline(WGPURenderPipeline) state tracking, shutdown race fix, atomic g_surfaceActive
        enc = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/encoding.cpp").read_text()
        self.assertIn("void bind_pipeline(WGPURenderPipeline pipeline", enc)
        beta_pipe = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gx/pipeline.cpp").read_text()
        self.assertIn("gfx::bind_pipeline(mainPipeline, pass);", beta_pipe)
        beta_rw = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/render_worker.cpp").read_text()
        self.assertNotIn("ItemType::Shutdown", beta_rw.split("void shutdown()")[1].split("void enqueue_begin_frame")[0])
        beta_gpu = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/webgpu/gpu.cpp").read_text()
        self.assertIn("g_surfaceActive.load(std::memory_order_acquire)", beta_gpu)

        # 3. Runtime HLE across all 4 platforms: inlinePump deferred waiter, OSUnlockMutex retrace guard, OSLockMutex order
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform
                nd = (base / "runtime/src/hle/net/network_deferred.cpp").read_text()
                self.assertIn("inlinePump", nd)
                self.assertNotIn("store.syncResults.erase(store.syncResults.begin())", nd)
                sched = (base / "runtime/src/hle/os/os_scheduler.cpp").read_text()
                self.assertIn("if (!VI_HLE_IsAdvancingRetrace())", sched)
                pc = (base / "aurora-main/lib/gfx/pipeline_cache.cpp").read_text()
                self.assertIn("std::lock_guard lock(g_pipelineCacheWriterMutex);\n      pipeline_cache_abort();", pc)
                gc = (base / "aurora-main/lib/webgpu/gpu_cache.cpp").read_text()
                self.assertIn('Log.error("Failed to insert row: {}", sqlite3_errmsg(db));\n    sqlite3_reset(store_stmt);', gc)

        # 4. iOS/tvOS SDL_INIT_AUDIO recovery on resume when Init ran while suspended
        for platform in ("ios", "tvos"):
            audio = (ROOT / "vendor/runtimes" / platform / "runtime/src/audio_backend.cpp").read_text()
            self.assertIn("SDL_WasInit(SDL_INIT_AUDIO) == 0", audio)

        # 5. Apple lexical path standardization (no /private mismatch) + main-thread audio interruption dispatch
        rr_ios = (ROOT / "apple/ios/KartPadRetroRewindInstaller.mm").read_text()
        self.assertIn("KartPadLexicalStandardizedPath", rr_ios)
        self.assertIn("kKartPadMaxMusicEntries = 4096", rr_ios)
        self.assertIn("uint64_t *bytesReadOut = nullptr", rr_ios)
        overlay = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("standardizedURL.path", overlay)

        # 6. Android manifest CONFIRM_INSTALL query + strict session ID guard
        manifest = (ROOT / "android/app/src/main/AndroidManifest.xml").read_text()
        self.assertIn("android.content.pm.action.CONFIRM_INSTALL", manifest)
        launcher = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadLaunchActivity.kt").read_text()
        self.assertIn("@Volatile private var updateInstalling = false", launcher)
        self.assertIn("if (expectedSessionId == -1 ||", launcher)
        self.assertIn("Could not verify Android's update confirmation screen.", launcher)
        rr_music = (ROOT / "android/app/src/main/java/dev/kartpad/android/RetroRewindMusic.java").read_text()
        self.assertIn("MAX_ZIP_ENTRIES = 4096", rr_music)

    def test_round7_wfc_dvd_splitscreen_wiimote_and_perf_contracts(self) -> None:
        # 1. Cross-runtime WFC networking, DVD #537, split-screen #127, #476 Nunchuk/WPAD, and Tier-1/2 perf
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform
                ns = (base / "runtime/src/hle/net/network_socket.cpp").read_text()
                self.assertIn("local.sin_addr.s_addr == htonl(INADDR_LOOPBACK)", ns)
                self.assertIn("value = TranslateSocketError(value, false);", ns)
                self.assertIn("const int hostVal = static_cast<int>(Memory::Read32(inBuf + 0x10));", ns)
                self.assertIn("static_cast<int32_t>(descriptors[i].wiiFd) >= 0", ns)

                nd = (base / "runtime/src/hle/net/network_deferred.cpp").read_text()
                self.assertIn("static_cast<int32_t>(work.descriptors[i].wiiFd) >= 0", nd)

                nssl = (base / "runtime/src/hle/net/network_ssl.cpp").read_text()
                self.assertIn("writeSession.nasWriteBuffer.assign(patched.begin(), patched.end() - out[1].size);", nssl)

                dvd = (base / "runtime/src/hle/storage/dvd.cpp").read_text()
                self.assertIn("if (g_fileEntries[mapped->second].size <= fstFile.size)", dvd)

                cp = (base / "aurora-main/lib/gx/command_processor.cpp").read_text()
                self.assertIn("s_cpRegisterCacheValid[0x30] = false;", cp)
                self.assertIn("s_cpRegisterCacheValid[0x40] = false;", cp)
                self.assertIn("g_gxState.bpRegCache[0x00] |= 0xFF000000u;", cp)
                self.assertIn("const bool leChanged = array.le != le;", cp)

                si = (base / "aurora-main/lib/gx/shader_info.cpp").read_text()
                self.assertIn("const float renderWidth = std::abs(g_gxState.renderViewport.width);", si)

                pc_h = (base / "aurora-main/lib/gfx/pipeline_cache.hpp").read_text()
                self.assertIn("wgpu::RenderPipeline (*createFn)(const Config&)", pc_h)

                kpad = (base / "runtime/src/hle/input/kpad.cpp").read_text()
                self.assertIn("kUFsAccX = 0x2A, kUFsAccY = 0x2C, kUFsAccZ = 0x2E, kUFsStickX = 0x30", kpad)
                self.assertIn("static const bool autoStart = []", kpad)

                wpad = (base / "runtime/src/hle/input/wpad.cpp").read_text()
                self.assertIn("WiiRemoteInput::IsRemoteChannel(chan) || KPAD_IsKeyboardChannelConnected(chan)", wpad)

                gx_dl = (base / "runtime/src/hle/gx/gx_dl.cpp").read_text()
                self.assertIn("struct LayoutShadow", gx_dl)

                os_sleep = (base / "runtime/src/hle/os/os_sleep.cpp").read_text()
                self.assertIn("gHasOutstandingParks", os_sleep)
                self.assertNotIn("const bool timerStillPending = SleepTimerIsPending(currentThread);", os_sleep)

        # 2. Android plaintext WFC SSL cert setup + Beta viewport/pool/texture perf + rating/health/thermal/input perf
        and_ssl = (ROOT / "vendor/runtimes/android/runtime/src/hle/net/network_ssl.cpp").read_text()
        self.assertIn("IsRetroPlaintextSslHost(g_sslSessions[sslId].hostname)", and_ssl)
        beta_gx = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gx/gx.cpp").read_text()
        self.assertIn("viewport.top != g_gxState.logicalViewport.top", beta_gx)
        beta_rec = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/recording.cpp").read_text()
        self.assertIn("recycle_frame_command_lists", beta_rec)
        beta_frame = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/frame.cpp").read_text()
        self.assertIn("detail::recycle_frame_command_lists(packet);", beta_frame)
        rating = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadRatingCompanion.kt").read_text()
        self.assertIn("penalizedVr in 0..MAX_V2_RATING", rating)
        self.assertIn("val matchedIds = selectedProfileIds.filter", rating)
        health = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadRuntimeHealth.kt").read_text()
        self.assertIn("sampleThermalHeadroom", health)
        self.assertIn("/proc/self/statm", health)

        # 3. Apple shell, Wiimote, and Mii/profile conflict fixes
        mii = (ROOT / "apple/shared/KartPadMiiManager.mm").read_text()
        self.assertIn("KartPadHasPendingProfileTransferManifest", mii)
        self.assertIn("KartPadHasPendingRetroRating()", mii)
        wiimote = (ROOT / "apple/macos/KartPadWiimotePairing.mm").read_text()
        self.assertIn("NormalizedBluetoothHex", wiimote)
        self.assertIn("_pairingGeneration", wiimote)
        mac_settings = (ROOT / "apple/macos/KartPadMacSettings.inc.mm").read_text()
        self.assertIn("if(parts.count<2) return;", mac_settings)
        overlay = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("http.statusCode != 200", overlay)

    def test_round8_adversarial_and_dvd_alignment_contracts(self) -> None:
        # 1. Runtime & Renderer Round 8 adversarial fixes across all 4 pins
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform
                nc = (base / "runtime/src/hle/net/network_core.cpp").read_text()
                self.assertIn("case ETIMEDOUT:\n        return -SO_ETIMEDOUT;", nc)
                ns = (base / "runtime/src/hle/net/network_socket.cpp").read_text()
                self.assertIn("result = (moreResult != -SO_EAGAIN) ? moreResult : -SO_ECONNRESET;", ns)
                dvd = (base / "runtime/src/hle/storage/dvd.cpp").read_text()
                self.assertIn("if (requestedLength > tempBuf.size()) {", dvd)
                fib = (base / "runtime/src/fiber_manager.cpp").read_text()
                self.assertIn("alreadyCurrentFiber = HostContext::IsCurrent(fiberHandle);", fib)

        # 2. Beta recording.cpp captures stable FrameOp* instead of concurrent deque indexing
        beta_rec = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/recording.cpp").read_text()
        self.assertIn("const FrameOp* op = &frame.ops[opIndex];", beta_rec)
        beta_enc = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/encoding.cpp").read_text()
        self.assertIn("bind_texture_bind_group", beta_enc)
        self.assertIn("set_dst_alpha_blend_constant", beta_enc)
        beta_si = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gx/shader_info.cpp").read_text()
        self.assertIn("g_gxState.preparedLightsDirty", beta_si)

        # 3. Mobile/tvOS port_reserved/assign_free_ports parity + macOS explicit None-port contract + audio resume + download task guard
        for platform in ("android", "ios", "tvos"):
            inp = (ROOT / "vendor/runtimes" / platform / "aurora-main/lib/input.cpp").read_text()
            self.assertIn("bool port_reserved(uint32_t port)", inp)
            self.assertIn("void assign_free_ports()", inp)
        mac_inp = (ROOT / "vendor/runtimes/macos/aurora-main/lib/input.cpp").read_text()
        self.assertIn("g_portPreferences[0].state == PortPreferenceState::Controller && !portClaimed[0]", mac_inp)
        self.assertIn("kPortPreferencesNewestReadable = 4", mac_inp)
        overlay = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("if (task != self.retroDownloadTask) return;", overlay)
        self.assertIn("if (downloadTask != self.retroDownloadTask || self.retroProgressAlert == nil) return;", overlay)
        self.assertIn("[[AVAudioSession sharedInstance] setActive:YES error:nil];\n    if (KartPadIosAudioHandleInterruption) KartPadIosAudioHandleInterruption(0);", overlay)

        # 4. Android & Apple profile transfer atomic pending-dir retirement + rollback + total entry cap
        prof_kt = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadProfileTransfer.kt").read_text()
        self.assertIn("MAX_TOTAL_ZIP_ENTRIES = 64", prof_kt)
        self.assertIn("PendingProfileTransfer.applied-", prof_kt)
        rr_ios = (ROOT / "apple/ios/KartPadRetroRewindInstaller.mm").read_text()
        self.assertIn("kKartPadProfileMaxTotalEntries = 64", rr_ios)
        self.assertIn("PendingProfileTransfer.applied-", rr_ios)

        # 5. Android thermal NaN cache clearing & pollGeneration + macOS Wiimote early-close restore
        thermal = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadThermalScaler.kt").read_text()
        self.assertIn("lastHeadroomValue = if (value != null && value.isFinite()) value else Float.NaN", thermal)
        self.assertIn("pollGeneration", thermal)
        wiimote = (ROOT / "apple/macos/KartPadWiimotePairing.mm").read_text()
        self.assertIn("RuntimeConfigFile::SetWiiRemotesEnabled(true);", wiimote)
        self.assertIn("if (_handedOff) {\n    SDL_SetHint(SDL_HINT_JOYSTICK_HIDAPI_WII, \"1\");", wiimote)

    def test_round9_audio_gx_preemption_and_android_lifecycle_contracts(self) -> None:
        # 1. Android #633 audio init-while-backgrounded + stale stream reopen on foreground resume
        and_audio = (ROOT / "vendor/runtimes/android/runtime/src/audio_backend.cpp").read_text()
        self.assertIn("if (SDL_WasInit(SDL_INIT_AUDIO) == 0)", and_audio)
        self.assertIn("foreground resume closed stale playback stream for reopen", and_audio)
        self.assertGreaterEqual(and_audio.count("g_pendingForegroundResume.load(std::memory_order_acquire)"), 3)

        # 2. Android preemption IRQ guard
        preempt = (ROOT / "vendor/runtimes/android/runtime/src/hle/os/os_preemption.cpp").read_text()
        self.assertIn("const int32_t irqState = OS__DisableInterrupts_801a65ac();\n    SelectThread_801a9c08(ctx);\n    OS__RestoreInterrupts_801a65d4(irqState);", preempt)

        # 3. Cross-runtime Audio DSP + GX HLE perf/memory/correctness fixes
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform / "runtime/src/hle"
                ax_mix = (base / "audio/ax_mix.cpp").read_text()
                self.assertIn("m_cmdListSize = sizeWords;", ax_mix)
                self.assertIn("out[2] = {updatesBegin + (gapBegin - updatesEnd), gapEnd, pbBytes - gapEnd};", ax_mix)
                audio = (base / "audio/audio.cpp").read_text()
                self.assertIn("if (!enabled || startAddr == 0 || length == 0 || sampleRate == 0)", audio)
                gx_tex = (base / "gx/gx_texture.cpp").read_text()
                self.assertNotIn("!IsPaletteTexFormat(slot->format)", gx_tex)
                self.assertIn("(!isPalette && cached.tlut != meta.tlut)", gx_tex)
                self.assertIn("g_boundTexMaps.fill(BoundTexInfo{});", gx_tex)
                gx_init = (base / "gx/gx_init.cpp").read_text()
                self.assertIn("Memory::Write8(kDlFifoAddr + kDlWrapFlagOffset, 0u);", gx_init)
                self.assertIn("GxNotifyDisplayListMemoryWrite(dlBase, dlSize);", gx_init)
                gx_obj = (base / "gx/gx_objects.cpp").read_text()
                self.assertIn("EvictOverwrittenGxObjectsForDma(addr, size);", gx_obj)
                self.assertIn("g_texObjSlotMemo = nullptr;", gx_obj)
                self.assertIn("extern \"C\" void GxNotifyGuestRamOverwrite(", gx_obj)
                gx_copy = (base / "gx/gx_copy.cpp").read_text()
                self.assertIn("if (boundStart < copyEnd && boundEnd > copyStart)", gx_copy)
                self.assertIn("if (g_ai.enabled && g_ai.length != 0 && blockDuration > 0.0)", audio)
                gx_dl = (base / "gx/gx_dl.cpp").read_text()
                self.assertIn("s_appliedArrays[attr].valid = false;", gx_dl)
                self.assertIn("maxIdxPtr = &entry.maxIdx;", gx_dl)

        # 4. Android UI-thread fsync elimination, deferred SQLite WAL clear, lifecycle cleanup & perf
        vk_opts = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadVulkanOptions.kt").read_text()
        self.assertIn("fun applyPendingCacheClear(", vk_opts)
        self.assertIn("existingRaw.equals(rawValue, ignoreCase = true)", vk_opts)
        act = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadActivity.kt").read_text()
        self.assertIn("override fun onDestroy()", act)
        self.assertIn("KartPadVulkanOptions.applyPendingCacheClear(cacheDir, filesDir)", act)
        self.assertIn("cachedControllerMapping", act)
        ov = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadOverlayView.kt").read_text()
        self.assertIn("mainHandler.removeCallbacksAndMessages(null)", ov)

    def test_round11_builder_security_and_retry_behavior(self) -> None:
        import http.client
        import ssl
        from kartpad_builder import net, packaging, pipeline, retro_rewind

        # 1. net.TRANSIENT includes ssl.SSLEOFError & http.client.HTTPException (and still rejects cert errors)
        self.assertTrue(issubclass(ssl.SSLEOFError, net.TRANSIENT))
        self.assertTrue(issubclass(http.client.BadStatusLine, net.TRANSIENT))
        self.assertTrue(net._certificate_failure(ssl.SSLCertVerificationError("certificate verify failed")))

        # 2. retro_rewind._validated_member_path rejects Windows backslashes, drive colons, NULs, and '.' segments
        for bad in (
            r"RetroRewind6\..\escape.txt",
            "RetroRewind6/C:evil.txt",
            "RetroRewind6/./file.txt",
            "RetroRewind6//file.txt",
            "RetroRewind6/file\x00.txt",
        ):
            with self.subTest(bad_member=bad):
                with self.assertRaises(Exception):
                    retro_rewind._validated_member_path(bad)

        # 3. packaging.audit_app rejects mixed-case forbidden names and escaping symlinks
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "KartPad.app"
            app.mkdir()
            (app / "KartPad").write_bytes(b"\xca\xfe\xba\xbe")
            (app / "Info.plist").write_bytes(
                b'<?xml version="1.0" encoding="UTF-8"?>'
                b'<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" '
                b'"http://www.apple.com/DTDs/PropertyList-1.0.dtd">'
                b'<plist version="1.0"><dict>'
                b'<key>CFBundleExecutable</key><string>KartPad</string>'
                b'<key>CFBundleIdentifier</key><string>dev.kartpad.app</string>'
                b'</dict></plist>'
            )
            (app / "RKSYS.DAT").write_bytes(b"secret")
            with self.assertRaises(packaging.PackageError):
                packaging.audit_app(app)
            (app / "RKSYS.DAT").unlink()

            outside = root / "outside.txt"
            outside.write_text("secret")
            (app / "escape.txt").symlink_to(outside)
            with self.assertRaises(packaging.PackageError):
                packaging.audit_app(app)
            (app / "escape.txt").unlink()

            # Reject backslash / colon / duplicate in additional_entries
            extra = root / "extra.txt"
            extra.write_text("ok")
            for bad_name in (r"foo\bar.txt", "C:evil.txt", "KartPadBuilderProvenance.json"):
                with self.assertRaises(packaging.PackageError):
                    packaging.package_unsigned_ipa(
                        app, root / "out.ipa", {"test": True}, additional_entries={bad_name: extra}
                    )

        # 4. write_translator_manifest quotes paths containing YAML comment/mapping sequences
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "dir # with: specials"
            root.mkdir()
            from kartpad_builder.profiles import Profile
            profile_path = ROOT / "builder/profiles/mkwii-rmcp01-rev0.json"
            profile = Profile(path=profile_path, data=json.loads(profile_path.read_text()))
            manifest = root / "manifest.yml"
            retro = retro_rewind.RetroRewindInputs(
                version="6.14.3",
                root=root / "rr",
                code_pul=root / "Code.pul",
                payload=root / "payload.bin",
            )
            pipeline.write_translator_manifest(profile, root, root / "ext", root / "tr", manifest, retro, root / "mod")
            text = manifest.read_text()
            self.assertIn(f'workspace_root: "{root}"', text)
            self.assertIn(f'display_name: "{profile.display_name}"', text)

    def test_round11_runtime_jni_apple_and_android_contracts(self) -> None:
        # 1. Android MbedTLS PEM NUL-termination, 0xFFFFFFFFu verify guard, EOF kClosed, Close() ssl reset
        mbed = (ROOT / "runtime/src/hle/net/android_mbedtls.cpp").read_text()
        self.assertIn("verify != 0 && verify != 0xFFFFFFFFu", mbed)
        self.assertIn("-----BEGIN CERTIFICATE-----", mbed)
        self.assertIn("if (result == 0) {\n    return Code(AndroidTlsResult::kClosed);", mbed)
        self.assertIn("mbedtls_ssl_free(&impl_->ssl);\n    mbedtls_ssl_init(&impl_->ssl);", mbed)

        # 2. CheckedGuestMemory grow-only backing + GuestScheduler context copy & exception cleanup + archive_extract root-file rejection
        mem = (ROOT / "runtime/src/memory/checked_guest_memory.cpp").read_text()
        self.assertIn("if (backing.size() < required)", mem)
        sched = (ROOT / "runtime/src/scheduler/guest_scheduler.cpp").read_text()
        self.assertIn("GuestCpuContext working_context{};", sched)
        self.assertIn("selected->snapshot.state = ThreadState::Cancelled;", sched)
        arch = (ROOT / "runtime/src/retro_rewind/archive_extract.cpp").read_text()
        self.assertIn("fcntl(staging, F_DUPFD_CLOEXEC, 0)", arch)
        self.assertIn("observation.selected && !directory && path.components.size() == 1", arch)

        # 3. Android JNI Modified UTF-8 safety, null/exception checks, rumble latch ordering
        slots = (ROOT / "android/app/src/main/cpp/kartpad_controller_slots_jni.cpp").read_text()
        self.assertNotIn("NewStringUTF", slots)
        self.assertIn("env->NewString(", slots)
        mii_jni = (ROOT / "android/app/src/main/cpp/kartpad_mii_jni.cpp").read_text()
        self.assertIn("if (value == nullptr) {", mii_jni)
        self.assertIn("if (slot < 0) {", mii_jni)
        rumble = (ROOT / "android/app/src/main/cpp/kartpad_runtime_settings_jni.cpp").read_text()
        self.assertIn("compare_exchange_strong(", rumble)
        self.assertIn("std::isfinite(rawMusic)", rumble)

        # 4. Apple UpdateCheck NSNumber check, MiiManager pending conflict + corrupt save restore, Wiimote/MacShell/tvOS/DSU/Motion
        upd = (ROOT / "apple/shared/KartPadUpdateCheck.inc.mm").read_text()
        self.assertIn("[draft isKindOfClass:NSNumber.class]", upd)
        mii = (ROOT / "apple/shared/KartPadMiiManager.mm").read_text()
        self.assertIn("KartPadHasConflictingNonMiiPendingChanges()", mii)
        self.assertIn("if(request==nil)", mii)
        wm = (ROOT / "apple/macos/KartPadWiimotePairing.mm").read_text()
        self.assertIn("if (sender != _pair) return;", wm)
        mac_shell = (ROOT / "apple/macos/KartPadMacShell.mm").read_text()
        self.assertIn("kKartPadPendingShaderCacheClearKey", mac_shell)
        self.assertIn("seekToEndReturningOffset:", mac_shell)
        tv = (ROOT / "apple/tvos/KartPadTVRuntimeHost.mm").read_text()
        self.assertIn("[KartPadRetroRewindInstaller isInstalled]", tv)
        dsu = (ROOT / "apple/mobile/KartPadDsuController.inc.mm").read_text()
        self.assertIn("std::recursive_mutex _lifecycleMutex;", dsu)
        motion = (ROOT / "apple/mobile/KartPadMotionSteering.mm").read_text()
        self.assertIn("std::remainder(value, 2.0 * M_PI)", motion)

        # 5. Android NativeRuntime launch latching, Download early-EOF resume, SaveStorage corrupt restore, Sound/Mods TOML, Storage rollback cleanup
        nr = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadNativeRuntime.kt").read_text()
        self.assertIn("fun resolveEngineForLaunch(", nr)
        dl = (ROOT / "android/app/src/main/java/dev/kartpad/android/RetroRewindArchiveDownload.java").read_text()
        self.assertIn("declaredLengthMatched && total < expectedBytes", dl)
        ss = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadSoundSettings.kt").read_text()
        self.assertIn('config.replace("\\r\\n", "\\n")', ss)
        mods = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadRetroRewindMods.kt").read_text()
        self.assertIn("stripUnquotedTomlComment", mods)
        self.assertIn("destination.deleteRecursively()", mods)
        pr = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadProblemReportActivity.kt").read_text()
        self.assertIn("var resultApplied = false", pr)

    def test_round12_aurora_renderer_and_hle_contracts(self) -> None:
        # 1. Cross-runtime Aurora Classic + Runtime HLE fixes
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform

                # Aurora Classic: identity cache eviction (#510), PNG limits & heap DecodeState,
                # DDS overflow/dimension caps, ByteBuffer OOM/self-move, postMtx bitset bounds,
                # DrawEncodeState dedup, EFB stack array
                gx = (base / "aurora-main/lib/gx/gx.cpp").read_text()
                self.assertIn("clear_texture_resolve_identity_cache()", gx)
                png = (base / "aurora-main/lib/gfx/png_io.cpp").read_text()
                self.assertIn("png_set_user_limits(", png)
                self.assertIn("std::make_unique<DecodeState>()", png)
                dds = (base / "aurora-main/lib/gfx/dds_io.cpp").read_text()
                self.assertIn("kMaxDdsDimension", dds)
                tex = (base / "aurora-main/lib/gfx/texture.cpp").read_text()
                self.assertIn("uint64_t", tex)
                tr = (base / "aurora-main/lib/gfx/texture_replacement.cpp").read_text()
                self.assertNotIn("follow_directory_symlink", tr)
                si = (base / "aurora-main/lib/gx/shader_info.cpp").read_text()
                self.assertIn("postMtxIdx < MaxPTTexMtx", si)
                efb = (base / "aurora-main/lib/gfx/efb_ram_copy.cpp").read_text()
                self.assertIn("constexpr size_t kPendingMapCapacity = 32;", efb)

                # Runtime HLE: THP WriteBlock guard + skip double table build, THP readable bounds,
                # Yaz0 fallback GxNotify + CopyMatch, printf LP64/%ls/INT32_MIN/width cap,
                # NAND atomic/lock/retry/root guards, WPAD scratch CpuContext, InputExpr depth/NaN
                thp = (base / "runtime/src/hle/thp_decoder.cpp").read_text()
                self.assertIn("if (blockX >= width || blockY >= height)", thp)
                self.assertIn("/*buildTables=*/false", thp)
                thp_v = (base / "runtime/src/hle/thp_video_decode.cpp").read_text()
                self.assertIn("!Memory::Contains(tileY, lumaBytes)", thp_v)
                szs = (base / "runtime/src/hle/egg_decomp.cpp").read_text()
                self.assertIn("ReadableSourceBytes(", szs)
                self.assertIn("CopyMatch(", szs)
                stdio = (base / "runtime/src/hle/c_stdio.cpp").read_text()
                self.assertIn("constexpr int kMaxFormatField = 65536;", stdio)
                self.assertIn("buildPiece(", stdio)
                nand_api = (base / "runtime/src/hle/storage/nand_api.cpp").read_text()
                self.assertIn("IsProtectedNandRoot(", nand_api)
                self.assertIn("renamex_np(", nand_api)
                self.assertIn('CommitAndCloseFd("NANDClose", fd, /*missingFdIsError=*/true)', nand_api)
                nand_async = (base / "runtime/src/hle/storage/nand_async.cpp").read_text()
                self.assertIn("IsHostPathWriteOrShadowOpen(", nand_async)
                common_gfx = (base / "aurora-main/lib/gfx/common.cpp").read_text()
                self.assertIn("encodeState.boundUniformOffset = UINT32_MAX;", common_gfx)
                wpad = (base / "runtime/src/hle/input/wpad.cpp").read_text()
                self.assertIn("CpuContext callbackCpu = *active;", wpad)
                iexpr = (base / "runtime/src/input_expr.cpp").read_text()
                self.assertIn("static constexpr int kMaxDepth = 64;", iexpr)
                self.assertIn("if (!std::isfinite(desired))", iexpr)
                esp = (base / "runtime/src/hle/esp.cpp").read_text()
                self.assertIn("!Memory::Contains(outPtr, 8)", esp)
                tt = (base / "runtime/src/hle/task_thread.cpp").read_text()
                self.assertIn("audioTableEntry > 0xFFFFFFFFull - 4u", tt)
                ib = (base / "runtime/src/input_bindings.cpp").read_text()
                self.assertIn("std::tolower(static_cast<unsigned char>(*c))", ib)

        # 2. Android-specific: Adreno repack skips unused g_storage uploads, Beta fixes, no Linux D-Bus on Android
        and_cp = (ROOT / "vendor/runtimes/android/aurora-main/lib/gx/command_processor.cpp").read_text()
        self.assertIn("skipIndexedStorage = repack && !gfx::kartpad_selfcheck::wanted()", and_cp)
        self.assertIn("if (!(repacked && !gfx::kartpad_selfcheck::wanted()))", and_cp)
        beta_tc = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/texture_convert.cpp").read_text()
        self.assertIn("arb_mip_check", beta_tc)
        beta_dl = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gx/dl.cpp").read_text()
        self.assertIn("uint64_t", beta_dl)
        ma = (ROOT / "vendor/runtimes/android/runtime/src/music_attenuation.cpp").read_text()
        self.assertIn("#elif defined(__linux__) && !defined(__ANDROID__)", ma)

    def test_round14_touch_disc_texture_mod_and_apple_ui_contracts(self) -> None:
        # 1. Android OverlayView coerceIn range guards + Layout Editor controller hide restore
        ov = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadOverlayView.kt").read_text()
        self.assertIn("if (minCenterX <= maxCenterX)", ov)
        self.assertIn("if (minDeltaX <= maxDeltaX)", ov)
        self.assertIn("visibility = if (hiddenForController) INVISIBLE else VISIBLE", ov)

        # 2. Android JNI DiscIO checked export caps + Windows backslash Game Data ZIP support + background delete
        disc_jni = (ROOT / "android/app/src/main/cpp/kartpad_discio_jni.cpp").read_text()
        self.assertIn("struct CheckedExportContext", disc_jni)
        self.assertIn("IsValidDiscEntryName", disc_jni)
        gds = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadGameDataStorage.kt").read_text()
        self.assertIn("entry.name.replace('\\\\', '/').trimEnd('/')", gds)
        act = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadActivity.kt").read_text()
        self.assertIn("Removing HD Textures", act)
        self.assertIn("Removing Retro Rewind Mods", act)

        # 3. Apple GameFiles FST size & depth caps + FloatingStick bounds-only reset
        gf = (ROOT / "apple/shared/KartPadGameFiles.h").read_text()
        self.assertIn("kMaxFstBytes", gf)
        self.assertIn("directories.size() > kMaxFstDepth", gf)
        fs = (ROOT / "apple/ios/KartPadFloatingStick.h").read_text()
        self.assertIn("_lastLayoutSize", fs)

        # 4. Apple RuntimeOverlayHost live gameDataReady, no alert self-dismiss retain cycle,
        #    background removals, and Player 1 controller slot check
        host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("if (!KartPadInstalledGameDataIsValid())", host)
        self.assertIn("[[KartPadPhysicalControllers sharedControllers] isPlayerConnected:0]", host)
        self.assertNotIn("[choice dismissViewControllerAnimated:", host)
        self.assertNotIn("[kind dismissViewControllerAnimated:", host)
        self.assertIn("Removing HD Textures", host)

        # 5. Apple RetroRewindInstaller streaming mod copy, NSRecursiveLock, rollback, CRLF normalization
        rr = (ROOT / "apple/ios/KartPadRetroRewindInstaller.mm").read_text()
        self.assertIn("KartPadStreamFileToPath(", rr)
        self.assertIn("KartPadModsLock()", rr)
        self.assertIn("KartPadActiveModStagingDirs()", rr)
        self.assertIn("[fm removeItemAtPath:finalPackDir error:nil];", rr)
        self.assertIn('stringByReplacingOccurrencesOfString:@"\\r\\n"', rr)

    def test_round15_16_17_gpu_hle_android_macos_contracts(self) -> None:
        # 1. Aurora Beta GPU/WebGPU hardening & performance fixes
        beta_gpu_h = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/webgpu/gpu.hpp").read_text()
        self.assertIn("extern std::atomic_bool g_surfaceActive;", beta_gpu_h)
        beta_gpu = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/webgpu/gpu.cpp").read_text()
        self.assertIn("wgpu::FeatureName::ImplicitDeviceSynchronization", beta_gpu)
        self.assertIn("vulkan_monolithic_pipeline_cache", beta_gpu)
        self.assertIn("dawn::native::PerformIdleTasks(g_device);", beta_gpu)
        self.assertIn("if (g_Resampler != SAMPLER_AREA || (source.size.width == width && source.size.height == height))", beta_gpu)
        self.assertIn("g_ResampleBindGroup = {};", beta_gpu)
        self.assertIn("if (g_graphicsConfig.msaaSamples > 1)", beta_gpu)

        beta_enc = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/encoding.cpp").read_text()
        self.assertIn('#include "../gx/frame_interpolation.hpp"', beta_enc)
        self.assertIn("gx::g_interpolationEncodeSlot < 0", beta_enc)

        beta_tex = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gx/texture.cpp").read_text()
        self.assertIn("s_slotTouchedFrame.fill(0);", beta_tex)
        # A copy such as a Mii face is drawn once and has no copy in game memory, so it must never expire.
        self.assertNotIn("g_gxState.copyTextures.erase(it", beta_tex)

        beta_regs = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gx/regs.cpp").read_text()
        self.assertIn("texture::invalidate_bindings();", beta_regs)

        beta_win = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/window.cpp").read_text()
        self.assertIn("std::atomic<float> g_frameBufferScale{0.f};", beta_win)
        self.assertIn("std::mutex g_presentAspectMutex;", beta_win)

        # 2. Cross-platform Classic Aurora & Runtime HLE fixes across all 4 runtimes
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform
                cl_gx = (base / "aurora-main/lib/gx/gx.cpp").read_text()
                self.assertIn("!= UINT32_MAX\n          ? 1u\n          : UINT32_MAX;", cl_gx)
                cl_cp = (base / "aurora-main/lib/gx/command_processor.cpp").read_text()
                self.assertIn("const u32 drawDstAlpha =", cl_cp)
                cl_win = (base / "aurora-main/lib/window.cpp").read_text()
                self.assertIn("std::atomic<float> g_frameBufferScale{0.f};", cl_win)
                self.assertIn("std::mutex g_presentAspectMutex;", cl_win)
                cl_dp = (base / "aurora-main/lib/gfx/depth_peek.cpp").read_text()
                self.assertNotIn('Log.fatal("Depth peek not supported with MSAA', cl_dp)
                cl_pal = (base / "aurora-main/lib/gfx/tex_palette_conv.cpp").read_text()
                self.assertIn("clamp(", cl_pal)

                # HLE storage, OS, input, GX, settings overlay
                riivo = (base / "runtime/src/hle/storage/riivolution.cpp").read_text()
                self.assertIn("RiivoSavePathWithinRoot(", riivo)
                self.assertLess(
                    riivo.index("if (fs::equivalent(cur, sdRoot, ec) && !ec)"),
                    riivo.index("if (!ec && fs::is_symlink(parentSt))"),
                )
                isfs = (base / "runtime/src/hle/storage/nand_isfs.cpp").read_text()
                self.assertIn("ISFS_EEXIST", isfs)
                self.assertIn("g_fdMutex", isfs)
                os_alarm = (base / "runtime/src/hle/os/os_alarm.cpp").read_text()
                self.assertIn("GuestInterruptCallbackContext", os_alarm)
                os_thread = (base / "runtime/src/hle/os/os_thread.cpp").read_text()
                self.assertIn("PropagateMutexOwnerPriority(", os_thread)
                wiimote = (base / "runtime/src/wii_remote_input.cpp").read_text()
                self.assertIn("s_seenMutex", wiimote)
                fifo = (base / "runtime/src/hle/gx/gx_fifo.cpp").read_text()
                self.assertIn("if (vtxCount == 0)", fifo)
                self.assertIn("packetBytes64 + 3ull <= g_hleGxState.fifoBytes.size()", fifo)
                dl = (base / "runtime/src/hle/gx/gx_dl.cpp").read_text()
                self.assertIn("s_appliedVtxAttrFmtValidMask", dl)
                self.assertIn("if (span64 == 0 || span64 > UINT32_MAX)", dl)
                gx_tx = (base / "runtime/src/hle/gx/gx_transform.cpp").read_text()
                self.assertIn("GuestToHostPtr(ma, 48)", gx_tx)
                self.assertGreaterEqual(gx_tx.count("if (!raw) return;"), 5)
                gx_cp = (base / "runtime/src/hle/gx/gx_copy.cpp").read_text()
                self.assertIn("if (const void* p = GuestToHostPtr(spa, 24))", gx_cp)
                so = (base / "runtime/src/settings_overlay.cpp").read_text()
                preset_block = so.split("kWiimoteNunchukPreset = {")[1].split("};")[0]
                self.assertIn('"dpad_up"', preset_block)
                self.assertIn('"dpad_right"', preset_block)

        # 3. Android Kotlin & AudioBackend + macOS Controllers fixes
        audio_and = (ROOT / "vendor/runtimes/android/runtime/src/audio_backend.cpp").read_text()
        self.assertIn("g_pendingBackgroundSuspend.load(std::memory_order_acquire)", audio_and)
        rr_worker = (ROOT / "android/app/src/main/java/dev/kartpad/android/RetroRewindInstallWorker.kt").read_text()
        self.assertIn("@Volatile\n    private var foregroundAvailable = true", rr_worker)
        self.assertIn("RetroRewindRelease.UPDATE_BYTES", rr_worker)
        tex_rep = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadTextureReplacements.kt").read_text()
        self.assertIn('replace("\\r\\n", "\\n")', tex_rep)
        launch = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadLaunchActivity.kt").read_text()
        self.assertIn("activeUpdateDialog", launch)
        self.assertIn("exportDiagnosticsPending", launch)
        mac_ctrl = (ROOT / "apple/macos/KartPadControllers.inc.mm").read_text()
        self.assertIn("if(!self.panel.visible) {", mac_ctrl)
        self.assertIn("self.status.frame=NSMakeRect(20,62,740,48);", mac_ctrl)

    def test_round18_19_beta_pacing_open_issues_and_apple_android_hardening(self) -> None:
        # 1. Aurora Beta: native present never dropped + credit deducted + background cache flush + surface release
        beta_aurora = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/aurora.cpp").read_text()
        self.assertIn("present(encoder, true, true);", beta_aurora)
        self.assertIn("tryPreferredBackends(true);", beta_aurora)
        self.assertIn("webgpu::release_surface();\n        window::destroy_window();", beta_aurora)
        beta_pres = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/gfx/presentation.cpp").read_text()
        self.assertIn("if (period != 0 && waitNanos > period)", beta_pres)
        beta_gpu = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/webgpu/gpu.cpp").read_text()
        self.assertIn("void serialize_pipeline_caches() noexcept", beta_gpu)
        self.assertIn("std::lock_guard lock(g_deviceLifecycleMutex);", beta_gpu)
        beta_gc = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/webgpu/gpu_cache.cpp").read_text()
        self.assertIn("void cache_shutdown() {\n  std::lock_guard lock(cache_mutex);", beta_gc)
        beta_win = (ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib/window.cpp").read_text()
        self.assertIn("webgpu::serialize_pipeline_caches();", beta_win)

        # 2. Android open issues (#634, #614, #637) & UI responsiveness
        nr = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadNativeRuntime.kt").read_text()
        self.assertIn("fun activeLabel(filesDir: File)", nr)
        rc = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadReportContext.kt").read_text()
        self.assertIn("KartPadNativeRuntime.activeEngine(context.filesDir)", rc)
        sp = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadShaderPrecompile.kt").read_text()
        self.assertIn("minOf(rowCount, budget.defaultBootBudget)", sp)
        sc = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadSpeedCheck.kt").read_text()
        self.assertIn("In 30 FPS Races mode", sc)
        self.assertIn("if (perfFpsValues.isNotEmpty()) perfFpsValues else diagFpsValues", sc)
        ss = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadSaveStorage.kt").read_text()
        self.assertIn("fun readPendingOrActive(", ss)
        rs = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadRatingStorage.kt").read_text()
        self.assertIn("readRawExistingDestination(", rs)
        gda = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadGameDataActivity.kt").read_text()
        self.assertIn("statusGeneration", gda)
        tr = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadTextureReplacements.kt").read_text()
        self.assertIn("AtomicBoolean(false)", tr)
        self.assertIn("fun cachedSummary(", tr)

        # 3. Apple security/privacy/WAL/open issues (#91, #100, #617, #634, #476)
        mii = (ROOT / "apple/shared/KartPadMiiManager.mm").read_text()
        self.assertIn("MergeRatingTables(data, nil, ids, error)", mii)
        rri = (ROOT / "apple/ios/KartPadRetroRewindInstaller.mm").read_text()
        self.assertIn("applyPendingShaderCacheClear", rri)
        self.assertIn("KartPadParseOverlayRootsLine(", rri)
        self.assertIn('[roots removeObject:@"RetroRewind/RetroRewind6"];', rri)
        host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("KartPadSweepStaleExportTempDirs();", host)
        self.assertIn("applyPendingShaderCacheClear", host)
        self.assertIn("KartPadPrimaryApplicationWindowScene();", host)
        self.assertIn("cleanupPendingExportTempDir", host)
        dsu = (ROOT / "apple/mobile/KartPadDsuController.inc.mm").read_text()
        self.assertIn("_resolveGeneration", dsu)
        self.assertIn("if (processor.Ingest(*parsed, nowMs))", dsu)
        self.assertIn("kClassicButtonMinus", dsu)
        wmp = (ROOT / "apple/macos/KartPadWiimotePairing.mm").read_text()
        self.assertIn("[device openConnection:self];", wmp)
        self.assertIn("connectionComplete:", wmp)

    def test_round20_21_perf_pentest_and_responsiveness_contracts(self) -> None:
        # 1. Cross-runtime Classic perf & pen-test hardening
        for platform in ("android", "ios", "macos", "tvos"):
            with self.subTest(platform=platform):
                base = ROOT / "vendor/runtimes" / platform
                gx = (base / "aurora-main/lib/gx/gx.cpp").read_text()
                self.assertIn("kPressureIdleRevisions = 192;", gx)
                self.assertIn("s_lastStaticPressureSweepRevision", gx)
                self.assertIn("store_cached_texture(obj, handle);\n        record_tex_obj_source_key", gx)
                tc = (base / "aurora-main/lib/gfx/texture_convert.cpp").read_text()
                self.assertIn("downscale_into(", tc)
                self.assertIn("mipPixels > SIZE_MAX / 4 - totalPixels", tc)
                tr = (base / "aurora-main/lib/gfx/texture_replacement.cpp").read_text()
                self.assertIn("if (dst == nullptr || blob.size() != static_cast<size_t>(n))", tr)
                ch = (base / "aurora-main/lib/gfx/common.hpp").read_text()
                self.assertIn("if (size > SIZE_MAX - m_length)", ch)
                dl = (base / "runtime/src/hle/gx/gx_dl.cpp").read_text()
                self.assertIn("s_appliedVtxDescPublishedMatchesHle", dl)
                self.assertIn("std::countr_zero(mask)", dl)
                rv = (base / "runtime/src/hle/storage/riivolution.cpp").read_text()
                self.assertIn("RiivoXmlWithinDepthBudget(", rv)
                self.assertIn("RiivoPatchExpansionWithinBudget(", rv)
                dvd = (base / "runtime/src/hle/storage/dvd.cpp").read_text()
                self.assertIn("kMaxFstBytes = 16 * 1024 * 1024", dvd)
                self.assertIn("isSafeFstName(", dvd)
                nfs = (base / "runtime/src/hle/storage/nand_fs.cpp").read_text()
                self.assertIn("kMaxU8ArchiveBytes = 32 * 1024 * 1024", nfs)
                isfs = (base / "runtime/src/hle/storage/nand_isfs.cpp").read_text()
                self.assertIn("ValidateIosVectorTable(", isfs)
                napi = (base / "runtime/src/hle/storage/nand_api.cpp").read_text()
                self.assertIn("ReadGuestNandPath(", napi)
                nasync = (base / "runtime/src/hle/storage/nand_async.cpp").read_text()
                self.assertIn("ReadGuestSafeOpenPath(", nasync)
                nssl = (base / "runtime/src/hle/net/network_ssl.cpp").read_text()
                self.assertIn("kMaxTlsRecordBuffer = 256u * 1024u", nssl)
                self.assertIn("ssl.encryptedExtra = std::move(encrypted);", nssl)
                nsock = (base / "runtime/src/hle/net/network_socket.cpp").read_text()
                self.assertIn("if (out.size() > 1 && out[1].address && out[1].size >= 4)", nsock)

        # 2. Aurora Beta perf & OOM/size-cap hardening
        beta = ROOT / "vendor/runtimes/android/aurora-wiicompiled/lib"
        self.assertIn("append_uninitialized(size_t size)", (beta / "internal.hpp").read_text())
        rec = (beta / "gfx/recording.cpp").read_text()
        self.assertIn("pass.commands = acquire_command_list(2048);", rec)
        self.assertIn("cachedTargetLayoutValid", rec)
        self.assertIn("target.append_uninitialized(length);", rec)
        rc = (beta / "gfx/resource_cache.cpp").read_text()
        self.assertIn("find_bind_group_raw(", rc)
        self.assertIn("sampler_ref_raw(", rc)
        self.assertIn("touch_bind_group(", rc)
        enc = (beta / "gfx/encoding.cpp").read_text()
        self.assertIn("bind_uniform_bind_group(", enc)
        self.assertIn("bind_index_buffer_u16(", enc)
        self.assertIn("find_bind_group_raw(ref)", enc)
        self.assertIn("gfx::bind_uniform_bind_group(", (beta / "gx/pipeline.cpp").read_text())
        self.assertIn("s_bindGroupFrontCache", (beta / "gx/gx.cpp").read_text())
        self.assertIn("kMaxDdsFileBytes = 128u * 1024u * 1024u", (beta / "gfx/dds_io.cpp").read_text())
        self.assertIn("kMaxPngFileBytes = 128u * 1024u * 1024u", (beta / "gfx/png_io.cpp").read_text())
        self.assertIn("mips = indices.mips;", (beta / "gfx/texture_convert.cpp").read_text())

        # 3. UI responsiveness, macOS #295, DSU zero-stick guard, & disc reader bounds
        self.assertIn("checkingSelectedMode", (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text())
        self.assertIn("runDriverActionAsync(", (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadGpuDriverSettings.kt").read_text())
        self.assertIn("runSafTransferAsync(", (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadActivity.kt").read_text())
        self.assertIn("private val stagingLock = Any()", (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadTextureReplacements.kt").read_text())
        self.assertIn("- (void)showRetroGhostManager", (ROOT / "apple/macos/KartPadMacShell.mm").read_text())
        self.assertIn("if (rawX == 0u && rawY == 0u)", (ROOT / "apple/mobile/KartPadDsuController.inc.mm").read_text())
        self.assertIn("HasBytesAt(", (ROOT / "apple/ios/KartPadDiscFormats.cpp").read_text())

        # 4. Round 22 final audit fixes (tvOS kpad include, MiiManager UTF-8/full-table safety, audio SDL_WasInit, VI RAII/underflow, dual-engine build)
        tv_kpad = (ROOT / "vendor/runtimes/tvos/runtime/src/hle/input/kpad.cpp").read_text()
        self.assertIn('#include "input_bindings.h"', tv_kpad)
        for p in ("ios", "tvos"):
            kp = (ROOT / "vendor/runtimes" / p / "runtime/src/hle/input/kpad.cpp").read_text()
            self.assertIn("g_previousButtons[chan] != 0 || g_previousClassicButtons[chan] != 0", kp)
        mii = (ROOT / "apple/shared/KartPadMiiManager.mm").read_text()
        self.assertIn('?: @"Track"', mii)
        self.assertIn("!ParseRatingTable(existing, existingEntries, existingPending, nullptr)", mii)
        for p in ("android", "ios", "macos", "tvos"):
            ab = (ROOT / "vendor/runtimes" / p / "runtime/src/audio_backend.cpp").read_text()
            self.assertIn("if (SDL_WasInit(SDL_INIT_AUDIO) == 0 && !SDL_InitSubSystem(SDL_INIT_AUDIO))", ab)
            vi = (ROOT / "vendor/runtimes" / p / "runtime/src/hle/vi.cpp").read_text()
            self.assertIn("struct RetraceGuard {", vi)
            self.assertIn("Memory::TryRead32(kEggSSystemAddr, sSystemPtr)", vi)
            self.assertIn("if (elapsed.count() > 0 && interval.count() > 0 && height > 0)", vi)
        self.assertIn("KARTPAD_ANDROID_INCLUDE_WIICOMPILED", (ROOT / "scripts/build-android-app.sh").read_text())
        self.assertIn("KARTPAD_ANDROID_REQUIRE_DUAL_ENGINE", (ROOT / "scripts/audit-android-bundle.sh").read_text())
        self.assertIn("KARTPAD_ANDROID_REQUIRE_DUAL_ENGINE", (ROOT / "scripts/audit-android-package.sh").read_text())


if __name__ == "__main__":
    unittest.main()
