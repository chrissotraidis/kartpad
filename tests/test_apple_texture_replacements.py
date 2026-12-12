"""Exercise Apple (iPhone/iPad & Mac) HD texture replacement validation, storage, and UI wiring (#618)."""
from __future__ import annotations

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class AppleTextureReplacementsTests(unittest.TestCase):
    def test_ios_texture_replacements_compile_and_behavior(self) -> None:
        if not shutil.which("xcrun"):
            self.skipTest("Apple SDK unavailable")
        harness = r'''
#import "KartPadRetroRewindInstaller.h"
#include <cassert>
#include <cstdlib>
#include <cstring>

int main(int argc, char **argv) {
  @autoreleasepool {
    assert(argc == 2);
    setenv("HOME", argv[1], 1);

    // 1. Filename rules match Aurora's Dolphin replacement naming.
    BOOL isMip = NO;
    assert([KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"tex1_256x256_0123456789abcdef_14.png" isSidecarMip:&isMip] && !isMip);
    assert([KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"tex1_128x64_m_deadbeef_6.DDS" isSidecarMip:&isMip] && !isMip);
    assert([KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"tex1_64x64_$_9.png" isSidecarMip:&isMip] && !isMip);
    assert([KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"tex1_256x256_0123456789abcdef_14_mip1.png" isSidecarMip:&isMip] && isMip);
    assert(![KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"tex1_0x64_0123_14.png" isSidecarMip:&isMip]);
    assert(![KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"readme.png" isSidecarMip:&isMip]);
    assert(![KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"tex1_64x64_zzzz_14.png" isSidecarMip:&isMip]);
    assert(![KartPadRetroRewindInstaller isValidTextureReplacementFilename:@"../tex1_64x64_1234_14.png" isSidecarMip:&isMip]);

    // 2. Default state is Off with 0 textures.
    assert(![KartPadRetroRewindInstaller textureReplacementsEnabled]);
    assert([KartPadRetroRewindInstaller textureReplacementCount] == 0);
    assert([[KartPadRetroRewindInstaller textureReplacementsMenuDetail] isEqualToString:@"Off"]);

    // 3. Config.toml toggle preserves unrelated sections and keys.
    NSString *support = [NSString stringWithUTF8String:argv[1]];
    [NSFileManager.defaultManager createDirectoryAtPath:support withIntermediateDirectories:YES attributes:nil error:nil];
    NSString *configPath = [support stringByAppendingPathComponent:@"Config.toml"];
    NSString *seedConfig = @"[video]\nwidescreen = false\n# texture_replacements = false\n\n[paths]\ndvd_root = \"GameData\"\n";
    assert([seedConfig writeToFile:configPath atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    NSError *error = nil;
    assert([KartPadRetroRewindInstaller setTextureReplacementsEnabled:YES error:&error]);
    assert([KartPadRetroRewindInstaller textureReplacementsEnabled]);
    NSString *after = [NSString stringWithContentsOfFile:configPath encoding:NSUTF8StringEncoding error:nil];
    assert([after containsString:@"texture_replacements = true"]);
    assert([after containsString:@"dvd_root = \"GameData\""]);
    assert([KartPadRetroRewindInstaller setTextureReplacementsEnabled:NO error:&error]);
    assert(![KartPadRetroRewindInstaller textureReplacementsEnabled]);

    // 4. Folder import validates PNG/DDS magic bytes, preserves subdirs, skips junk, and updates cache.
    NSString *srcFolder = [NSString stringWithFormat:@"%s/src_pack/texture_replacements/HUD", argv[1]];
    [NSFileManager.defaultManager createDirectoryAtPath:srcFolder withIntermediateDirectories:YES attributes:nil error:nil];
    const uint8_t validPng[] = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};
    const uint8_t validDds[] = {0x44, 0x44, 0x53, 0x20, 0x7C, 0, 0, 0};
    assert([[NSData dataWithBytes:validPng length:sizeof(validPng)]
        writeToFile:[srcFolder stringByAppendingPathComponent:@"tex1_256x256_0123456789abcdef_14.png"] atomically:YES]);
    assert([[NSData dataWithBytes:validPng length:sizeof(validPng)]
        writeToFile:[srcFolder stringByAppendingPathComponent:@"tex1_256x256_0123456789abcdef_14_mip1.png"] atomically:YES]);
    assert([[NSData dataWithBytes:validDds length:sizeof(validDds)]
        writeToFile:[srcFolder stringByAppendingPathComponent:@"tex1_128x128_deadbeef_6.dds"] atomically:YES]);
    assert([@"not-a-png" writeToFile:[srcFolder stringByAppendingPathComponent:@"tex1_64x64_badbad_14.png"]
                          atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    assert([@"hello" writeToFile:[srcFolder stringByAppendingPathComponent:@"README.txt"]
                      atomically:YES encoding:NSUTF8StringEncoding error:nil]);

    NSUInteger added = 0, skipped = 0;
    NSURL *packUrl = [NSURL fileURLWithPath:[NSString stringWithFormat:@"%s/src_pack", argv[1]] isDirectory:YES];
    assert([KartPadRetroRewindInstaller importTextureReplacementsFromURL:packUrl added:&added skipped:&skipped error:&error]);
    assert(added == 2);
    assert(skipped == 2);
    assert([KartPadRetroRewindInstaller textureReplacementCount] == 2);
    assert([[KartPadRetroRewindInstaller textureReplacementsMenuDetail] isEqualToString:@"Off · 2 textures"]);

    // 5. Remove all cleans folder & summary cache and disables Config.toml.
    assert([KartPadRetroRewindInstaller setTextureReplacementsEnabled:YES error:&error]);
    assert([[KartPadRetroRewindInstaller textureReplacementsMenuDetail] isEqualToString:@"On · 2 textures"]);
    NSUInteger removed = [KartPadRetroRewindInstaller removeAllTextureReplacements];
    assert(removed == 2);
    assert(![KartPadRetroRewindInstaller textureReplacementsEnabled]);
    assert([KartPadRetroRewindInstaller textureReplacementCount] == 0);

    // 6. Renderer options (skip_unready_pipelines & disable_copy_filter) default YES and persist.
    assert([KartPadRetroRewindInstaller skipUnreadyPipelinesEnabled]);
    assert([KartPadRetroRewindInstaller disableCopyFilterEnabled]);
    assert([KartPadRetroRewindInstaller setSkipUnreadyPipelinesEnabled:NO error:&error]);
    assert(![KartPadRetroRewindInstaller skipUnreadyPipelinesEnabled]);
    assert([KartPadRetroRewindInstaller setDisableCopyFilterEnabled:NO error:&error]);
    assert(![KartPadRetroRewindInstaller disableCopyFilterEnabled]);
    assert([KartPadRetroRewindInstaller setSkipUnreadyPipelinesEnabled:YES error:&error]);
    assert([KartPadRetroRewindInstaller skipUnreadyPipelinesEnabled]);

    // 7. Shader cache inspection & selective vs full clear.
    NSString *cacheDir = [support stringByAppendingPathComponent:@"Cache"];
    [NSFileManager.defaultManager createDirectoryAtPath:cacheDir withIntermediateDirectories:YES attributes:nil error:nil];
    NSData *blob = [NSMutableData dataWithLength:2048];
    assert([blob writeToFile:[cacheDir stringByAppendingPathComponent:@"dawn_cache.db"] atomically:YES]);
    assert([blob writeToFile:[cacheDir stringByAppendingPathComponent:@"dawn_cache.db-wal"] atomically:YES]);
    assert([blob writeToFile:[cacheDir stringByAppendingPathComponent:@"pipeline_cache.db"] atomically:YES]);
    NSDictionary *stats = [KartPadRetroRewindInstaller shaderCacheStats];
    assert([stats[@"driverBytes"] unsignedLongLongValue] == 4096ULL);
    assert([stats[@"shaderBytes"] unsignedLongLongValue] == 2048ULL);
    assert([KartPadRetroRewindInstaller clearDriverShaderCache] == 2);
    NSDictionary *afterDriver = [KartPadRetroRewindInstaller shaderCacheStats];
    assert([afterDriver[@"driverBytes"] unsignedLongLongValue] == 0ULL);
    assert([afterDriver[@"shaderBytes"] unsignedLongLongValue] == 2048ULL);
    assert([KartPadRetroRewindInstaller clearAllShaderCaches] == 1);
    NSDictionary *afterAll = [KartPadRetroRewindInstaller shaderCacheStats];
    assert([afterAll[@"shaderBytes"] unsignedLongLongValue] == 0ULL);
  }
  return 0;
}
'''
        with tempfile.TemporaryDirectory(prefix="kartpad-apple-textures-") as temp:
            temp_path = Path(temp)
            # Minimal stub headers for minizip-ng & release header so the installer unit compiles standalone.
            stub_inc = temp_path / "stubs"
            stub_inc.mkdir()
            (stub_inc / "kartpad_retro_rewind_release.h").write_text(
                '#pragma once\n'
                '#define KARTPAD_RR_VERSION "6.13.5"\n'
                '#define KARTPAD_RR_PACK_VERSION "6.13.5"\n'
                '#define KARTPAD_RR_ROOT "RetroRewind6"\n'
                '#define KARTPAD_RR_VERSION_MANIFEST_URL "https://example.invalid/version.txt"\n'
                '#define KARTPAD_RR_ARCHIVE_URL "https://example.invalid/rr.zip"\n'
                '#define KARTPAD_RR_ARCHIVE_BYTES 1024ULL\n'
                '#define KARTPAD_RR_ARCHIVE_SHA256 "0000000000000000000000000000000000000000000000000000000000000000"\n'
                '#define KARTPAD_RR_UPDATE_URL ""\n'
                '#define KARTPAD_RR_UPDATE_BYTES 0ULL\n'
                '#define KARTPAD_RR_UPDATE_SHA256 ""\n'
                '#define KARTPAD_RR_HAS_UPDATE 0\n'
                '#define KARTPAD_RR_CODE_PUL_PATH "Binaries/Code.pul"\n'
                '#define KARTPAD_RR_CODE_PUL_BYTES 16ULL\n'
                '#define KARTPAD_RR_CODE_PUL_SHA256 "0000000000000000000000000000000000000000000000000000000000000000"\n'
                '#define KARTPAD_RR_XML_PATH "xml/RetroRewind6.xml"\n'
                '#define KARTPAD_RR_XML_BYTES 16ULL\n'
                '#define KARTPAD_RR_XML_SHA256 "0000000000000000000000000000000000000000000000000000000000000000"\n'
                '#define KARTPAD_RR_MAXIMUM_EXPANDED_BYTES (1024ULL * 1024ULL)\n'
                '#define KARTPAD_RR_UPDATE_MAXIMUM_EXPANDED_BYTES (1024ULL * 1024ULL)\n'
                '#define KARTPAD_RR_REQUIRED_FILES {}\n'
            )
            (stub_inc / "mz.h").write_text(
                '#pragma once\n#include <stdint.h>\n'
                '#define MZ_OK 0\n#define MZ_END_OF_LIST -100\n#define MZ_ZIP_FLAG_ENCRYPTED 1\n'
                '#define MZ_COMPRESS_METHOD_DEFLATE 8\n'
            )
            (stub_inc / "mz_strm.h").write_text('#pragma once\n')
            (stub_inc / "mz_zip.h").write_text(
                '#pragma once\n#include "mz.h"\n'
                'typedef struct { const char *filename; uint16_t filename_size; uint16_t compression_method; int64_t uncompressed_size; uint16_t flag; uint32_t external_fa; uint16_t version_madeby; } mz_zip_file;\n'
                'static inline int32_t mz_zip_attrib_is_dir(uint32_t a, uint16_t b) { (void)a; (void)b; return -1; }\n'
                'static inline int32_t mz_zip_attrib_is_symlink(uint32_t a, uint16_t b) { (void)a; (void)b; return -1; }\n'
            )
            (stub_inc / "mz_zip_rw.h").write_text(
                '#pragma once\n#include "mz_zip.h"\n'
                'static inline void *mz_zip_reader_create(void) { return nullptr; }\n'
                'static inline void mz_zip_reader_delete(void **h) { (void)h; }\n'
                'static inline int32_t mz_zip_reader_open_file(void *h, const char *p) { (void)h; (void)p; return -1; }\n'
                'static inline int32_t mz_zip_reader_close(void *h) { (void)h; return 0; }\n'
                'static inline int32_t mz_zip_reader_goto_first_entry(void *h) { (void)h; return MZ_END_OF_LIST; }\n'
                'static inline int32_t mz_zip_reader_goto_next_entry(void *h) { (void)h; return MZ_END_OF_LIST; }\n'
                'static inline int32_t mz_zip_reader_entry_get_info(void *h, mz_zip_file **i) { (void)h; (void)i; return -1; }\n'
                'static inline int32_t mz_zip_reader_entry_is_dir(void *h) { (void)h; return -1; }\n'
                'static inline int32_t mz_zip_reader_entry_save_buffer(void *h, void *b, int32_t l) { (void)h; (void)b; (void)l; return -1; }\n'
                'static inline int32_t mz_zip_reader_entry_save_file(void *h, const char *p) { (void)h; (void)p; return -1; }\n'
                'static inline void *mz_zip_writer_create(void) { return nullptr; }\n'
                'static inline void mz_zip_writer_delete(void **h) { (void)h; }\n'
                'static inline int32_t mz_zip_writer_open_file(void *h, const char *p, int64_t d, uint8_t a) { (void)h; (void)p; (void)d; (void)a; return -1; }\n'
                'static inline int32_t mz_zip_writer_close(void *h) { (void)h; return 0; }\n'
                'static inline void mz_zip_writer_set_compress_method(void *h, uint16_t m) { (void)h; (void)m; }\n'
                'static inline int32_t mz_zip_writer_add_buffer(void *h, void *b, int32_t l, mz_zip_file *i) { (void)h; (void)b; (void)l; (void)i; return -1; }\n'
            )

            test_mm = temp_path / "test_textures.mm"
            test_mm.write_text(harness)
            exe = temp_path / "test_textures"
            subprocess.run([
                "xcrun", "clang++", "-std=c++17", "-fobjc-arc", "-Wall", "-Wextra",
                "-DKARTPAD_TEST_SUPPORT_ROOT_ENV=1",
                "-framework", "Foundation",
                "-I", str(stub_inc),
                "-I", str(ROOT / "apple/ios"),
                "-I", str(ROOT / "runtime/include"),
                str(ROOT / "apple/ios/KartPadRetroRewindInstaller.mm"),
                str(ROOT / "runtime/src/retro_rewind/archive_path.cpp"),
                str(ROOT / "runtime/src/retro_rewind/archive_scan.cpp"),
                str(test_mm),
                "-o", str(exe),
            ], check=True)
            fake_support = temp_path / "support"
            fake_support.mkdir()
            import os
            env = dict(os.environ)
            env["KARTPAD_TEST_SUPPORT_ROOT"] = str(fake_support)
            subprocess.run([str(exe), str(fake_support)], env=env, check=True)

    def test_ios_and_macos_wire_hd_texture_replacements(self) -> None:
        ios_host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        mac_settings = (ROOT / "apple/macos/KartPadMacSettings.inc.mm").read_text()
        mac_shell = (ROOT / "apple/macos/KartPadMacShell.mm").read_text()

        self.assertIn('actionWithTitle:@"HD Textures…"', ios_host)
        self.assertIn('identifier:@"dev.kartpad.hd-textures"', ios_host)
        self.assertIn("showTextureReplacements", ios_host)
        self.assertIn("importTextureReplacementsFromURLs:", ios_host)
        self.assertIn('actionWithTitle:@"Skip Unready Shaders"', ios_host)
        self.assertIn('actionWithTitle:@"Disable Wii Copy Filter"', ios_host)
        self.assertIn('actionWithTitle:@"Shader Cache…"', ios_host)
        self.assertIn("aurora_set_skip_unready_pipelines", ios_host)
        self.assertIn("aurora_set_disable_copy_filter", ios_host)
        self.assertIn("showShaderCacheManager", ios_host)

        self.assertIn('video.texture_replacements', mac_settings)
        self.assertIn("Open HD Textures Folder", mac_settings)
        self.assertIn("Clear Shader Cache…", mac_settings)
        self.assertIn("showTextureReplacements:", mac_shell)
        self.assertIn("clearShaderCache:", mac_shell)


if __name__ == "__main__":
    unittest.main()
