"""Exercise Apple Full Profile Transfer (#234) and Retro Rewind Mods (#617) end to end."""
from __future__ import annotations

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class AppleProfileAndModsTests(unittest.TestCase):
    def test_ios_profile_transfer_and_retro_mods_compile_and_behavior(self) -> None:
        if not shutil.which("xcrun"):
            self.skipTest("Apple SDK unavailable")

        # Tiny deterministic archive container implementing the mz_zip_writer/reader API
        # for native ObjC++ round-trip tests (validates exact manifest/hash/bytes/security guards).
        mz_rw_stub = r'''#pragma once
#include "mz_zip.h"
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

struct KPZipEntry {
  std::string name;
  std::vector<uint8_t> data;
  uint16_t flag = 0;
  mz_zip_file info = {};
};

struct KPZipWriter {
  std::string path;
  std::vector<KPZipEntry> entries;
};

struct KPZipReader {
  std::vector<KPZipEntry> entries;
  size_t index = 0;
  bool valid = false;
};

static inline void *mz_zip_writer_create(void) { return new KPZipWriter(); }
static inline void mz_zip_writer_delete(void **h) {
  if (h && *h) { delete static_cast<KPZipWriter *>(*h); *h = nullptr; }
}
static inline void mz_zip_writer_set_compress_method(void *h, uint16_t m) { (void)h; (void)m; }
static inline int32_t mz_zip_writer_open_file(void *h, const char *p, int64_t d, uint8_t a) {
  (void)d; (void)a;
  if (!h || !p) return -1;
  static_cast<KPZipWriter *>(h)->path = p;
  return MZ_OK;
}
static inline int32_t mz_zip_writer_add_buffer(void *h, void *b, int32_t l, mz_zip_file *i) {
  if (!h || !i || !i->filename || l < 0) return -1;
  KPZipEntry e;
  e.name.assign(i->filename, i->filename_size);
  e.data.resize(static_cast<size_t>(l));
  if (l > 0) memcpy(e.data.data(), b, static_cast<size_t>(l));
  static_cast<KPZipWriter *>(h)->entries.push_back(std::move(e));
  return MZ_OK;
}
static inline int32_t mz_zip_writer_close(void *h) {
  auto *w = static_cast<KPZipWriter *>(h);
  if (!w || w->path.empty()) return -1;
  FILE *f = fopen(w->path.c_str(), "wb");
  if (!f) return -1;
  const char magic[4] = {'K', 'P', 'Z', '1'};
  fwrite(magic, 1, 4, f);
  uint32_t count = static_cast<uint32_t>(w->entries.size());
  fwrite(&count, sizeof(count), 1, f);
  for (const auto &e : w->entries) {
    uint32_t nlen = static_cast<uint32_t>(e.name.size());
    uint32_t dlen = static_cast<uint32_t>(e.data.size());
    fwrite(&nlen, sizeof(nlen), 1, f);
    fwrite(&dlen, sizeof(dlen), 1, f);
    fwrite(e.name.data(), 1, nlen, f);
    if (dlen > 0) fwrite(e.data.data(), 1, dlen, f);
  }
  fclose(f);
  return MZ_OK;
}

static inline void *mz_zip_reader_create(void) { return new KPZipReader(); }
static inline void mz_zip_reader_delete(void **h) {
  if (h && *h) { delete static_cast<KPZipReader *>(*h); *h = nullptr; }
}
static inline int32_t mz_zip_reader_open_file(void *h, const char *p) {
  auto *r = static_cast<KPZipReader *>(h);
  if (!r || !p) return -1;
  FILE *f = fopen(p, "rb");
  if (!f) return -1;
  char magic[4] = {};
  if (fread(magic, 1, 4, f) != 4 || memcmp(magic, "KPZ1", 4) != 0) { fclose(f); return -1; }
  uint32_t count = 0;
  if (fread(&count, sizeof(count), 1, f) != 1) { fclose(f); return -1; }
  r->entries.clear();
  for (uint32_t i = 0; i < count; ++i) {
    uint32_t nlen = 0, dlen = 0;
    if (fread(&nlen, sizeof(nlen), 1, f) != 1 || fread(&dlen, sizeof(dlen), 1, f) != 1) { fclose(f); return -1; }
    KPZipEntry e;
    e.name.resize(nlen);
    e.data.resize(dlen);
    if (nlen > 0 && fread(e.name.data(), 1, nlen, f) != nlen) { fclose(f); return -1; }
    if (dlen > 0 && fread(e.data.data(), 1, dlen, f) != dlen) { fclose(f); return -1; }
    r->entries.push_back(std::move(e));
  }
  fclose(f);
  r->index = 0;
  r->valid = true;
  return MZ_OK;
}
static inline int32_t mz_zip_reader_close(void *h) { (void)h; return MZ_OK; }
static inline int32_t mz_zip_reader_goto_first_entry(void *h) {
  auto *r = static_cast<KPZipReader *>(h);
  if (!r || !r->valid || r->entries.empty()) return MZ_END_OF_LIST;
  r->index = 0;
  return MZ_OK;
}
static inline int32_t mz_zip_reader_goto_next_entry(void *h) {
  auto *r = static_cast<KPZipReader *>(h);
  if (!r || !r->valid || r->index + 1 >= r->entries.size()) return MZ_END_OF_LIST;
  r->index += 1;
  return MZ_OK;
}
static inline int32_t mz_zip_reader_entry_get_info(void *h, mz_zip_file **i) {
  auto *r = static_cast<KPZipReader *>(h);
  if (!r || r->index >= r->entries.size()) return -1;
  auto &e = r->entries[r->index];
  e.info.filename = e.name.c_str();
  e.info.filename_size = static_cast<uint16_t>(e.name.size());
  e.info.uncompressed_size = static_cast<int64_t>(e.data.size());
  e.info.flag = e.flag;
  *i = &e.info;
  return MZ_OK;
}
static inline int32_t mz_zip_reader_entry_is_dir(void *h) { (void)h; return -1; }
static inline int32_t mz_zip_reader_entry_save_buffer(void *h, void *b, int32_t l) {
  auto *r = static_cast<KPZipReader *>(h);
  if (!r || r->index >= r->entries.size()) return -1;
  auto &e = r->entries[r->index];
  if (static_cast<size_t>(l) != e.data.size()) return -1;
  if (l > 0) memcpy(b, e.data.data(), static_cast<size_t>(l));
  return MZ_OK;
}
static inline int32_t mz_zip_reader_entry_save_file(void *h, const char *p) { (void)h; (void)p; return -1; }
'''

        harness = r'''
#import "KartPadRetroRewindInstaller.h"
#include "retro_catalog_fixture.h"
#include <algorithm>
#include <cassert>
#include <cstdint>
#include <cstdlib>
#include <cstring>

static uint32_t MakeCrc32(const uint8_t *b, size_t n) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < n; ++i) {
    crc ^= b[i];
    for (int bit = 0; bit < 8; ++bit) crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
  }
  return ~crc;
}

static NSData *MakeSettingTxt(NSString *serial) {
  NSString *text = [NSString stringWithFormat:
      @"AREA=EUR\r\nMODEL=RVL-001(EUR)\r\nDVD=0\r\nMPCH=0x7FFE\r\nCODE=LEH\r\nSERNO=%@\r\nVIDEO=PAL\r\nGAME=EU\r\n",
      serial];
  NSMutableData *out = [NSMutableData dataWithLength:256];
  uint8_t *b = static_cast<uint8_t *>(out.mutableBytes);
  uint32_t key = 0x73b5dbfau;
  const char *raw = text.UTF8String;
  for (size_t i = 0; raw[i] != '\0' && i < 256; ++i) {
    b[i] = static_cast<uint8_t>((static_cast<uint8_t>(raw[i]) ^ (key & 0xffu)));
    key = (key << 1) | (key >> 31);
  }
  return out;
}

static NSData *MakeValidMiiDb(uint8_t seed) {
  NSMutableData *out = [NSMutableData dataWithLength:779968];
  uint8_t *b = static_cast<uint8_t *>(out.mutableBytes);
  memcpy(b, "RNOD", 4);
  b[0x20] = seed;
  uint16_t crc = 0;
  for (size_t i = 0; i < 0x1F1DE; ++i) {
    crc ^= static_cast<uint16_t>(static_cast<uint16_t>(b[i]) << 8);
    for (int bit = 0; bit < 8; ++bit) crc = (crc & 0x8000u) ? static_cast<uint16_t>((crc << 1) ^ 0x1021u) : static_cast<uint16_t>(crc << 1);
  }
  b[0x1F1DE] = static_cast<uint8_t>((crc >> 8) & 0xffu);
  b[0x1F1DF] = static_cast<uint8_t>(crc & 0xffu);
  return out;
}

static NSData *MakeValidSave(uint8_t seed) {
  NSMutableData *out = [NSMutableData dataWithLength:0x2bc000];
  uint8_t *b = static_cast<uint8_t *>(out.mutableBytes);
  memcpy(b, "RKSD0006", 8);
  b[0x100] = seed;
  uint32_t crc = MakeCrc32(b, 0x27ffc);
  b[0x27ffc] = static_cast<uint8_t>((crc >> 24) & 0xffu);
  b[0x27ffd] = static_cast<uint8_t>((crc >> 16) & 0xffu);
  b[0x27ffe] = static_cast<uint8_t>((crc >> 8) & 0xffu);
  b[0x27fff] = static_cast<uint8_t>(crc & 0xffu);
  return out;
}

static NSData *MakeValidRatingV2(uint32_t pid, uint32_t vr, uint32_t br, bool withPending) {
  NSMutableData *out = [NSMutableData dataWithLength:withPending ? 1216 : 1208];
  uint8_t *b = static_cast<uint8_t *>(out.mutableBytes);
  auto put32 = [](uint8_t *p, uint32_t v) {
    p[0] = static_cast<uint8_t>((v >> 24) & 0xffu); p[1] = static_cast<uint8_t>((v >> 16) & 0xffu);
    p[2] = static_cast<uint8_t>((v >> 8) & 0xffu); p[3] = static_cast<uint8_t>(v & 0xffu);
  };
  put32(b, 0x52525254u);
  b[4] = 0; b[5] = 2; b[6] = 0; b[7] = 100;
  put32(b + 8, pid); put32(b + 12, vr); put32(b + 16, br);
  if (withPending) { put32(b + 1208, 0); put32(b + 1212, 0); }
  return out;
}

static NSData *MakeValidFriendList(uint8_t seed) {
  NSMutableData *out = [NSMutableData dataWithLength:59520];
  memset(out.mutableBytes, seed, 59520);
  return out;
}

static void WriteFile(NSString *root, NSString *rel, NSData *data) {
  NSString *path = [root stringByAppendingPathComponent:rel];
  [NSFileManager.defaultManager createDirectoryAtPath:path.stringByDeletingLastPathComponent
                          withIntermediateDirectories:YES attributes:nil error:nil];
  assert([data writeToFile:path atomically:YES]);
}

int main(int argc, char **argv) {
  @autoreleasepool {
    assert(argc == 2);
    NSString *base = [NSString stringWithUTF8String:argv[1]];
    NSString *devA = [base stringByAppendingPathComponent:@"devA"];
    NSString *devB = [base stringByAppendingPathComponent:@"devB"];

    // --- Part 1: Full Profile Transfer (#234) ---
    setenv("KARTPAD_TEST_SUPPORT_ROOT", devA.UTF8String, 1);
    NSData *settingA = MakeSettingTxt(@"123456789");
    NSData *miiA = MakeValidMiiDb(17);
    NSData *origA = MakeValidSave(33);
    NSData *retroA = MakeValidSave(44);
    NSData *ratingA = MakeValidRatingV2(424242u, 750000u, 620000u, true);
    NSData *friendA = MakeValidFriendList(0x5A);
    WriteFile(devA, @"NAND/title/00000001/00000002/data/setting.txt", settingA);
    WriteFile(devA, @"NAND/shared2/menu/FaceLib/RFL_DB.dat", miiA);
    WriteFile(devA, @"NAND/title/00010004/524d4350/data/rksys.dat", origA);
    WriteFile(devA, @"RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat", retroA);
    WriteFile(devA, @"NAND/shared2/Pulsar/RRRating/RRRating.pul", ratingA);
    WriteFile(devA, @"NAND/shared2/Pulsar/RRFriend/RRFriend.pul", friendA);

    NSURL *zipUrl = [NSURL fileURLWithPath:[base stringByAppendingPathComponent:@"profile.zip"]];
    NSError *error = nil;
    NSDictionary *exported = [KartPadRetroRewindInstaller exportFullProfileToURL:zipUrl countryCode:@"us" error:&error];
    assert(exported != nil && error == nil);
    assert([exported[@"components"] count] == 6);
    assert([exported[@"country"] isEqualToString:@"US"]);

    // Switch to Device B with existing different data to verify backups.
    setenv("KARTPAD_TEST_SUPPORT_ROOT", devB.UTF8String, 1);
    NSData *settingB = MakeSettingTxt(@"987654321");
    NSData *origB = MakeValidSave(99);
    WriteFile(devB, @"NAND/title/00000001/00000002/data/setting.txt", settingB);
    WriteFile(devB, @"NAND/title/00010004/524d4350/data/rksys.dat", origB);

    // Conflicting pending must be rejected.
    assert([KartPadRetroRewindInstaller stageFullProfileImportFromURL:zipUrl hasConflictingPending:YES error:&error] == nil);

    // Stage and verify live files remain untouched until cold launch apply.
    NSDictionary *staged = [KartPadRetroRewindInstaller stageFullProfileImportFromURL:zipUrl hasConflictingPending:NO error:&error];
    assert(staged != nil && [staged[@"hasConsoleIdentity"] boolValue]);
    assert(KartPadRetroRewindInstaller.hasPendingProfileTransfer);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"NAND/title/00000001/00000002/data/setting.txt"]] isEqualToData:settingB]);

    // Cancel and re-stage.
    assert([KartPadRetroRewindInstaller cancelPendingProfileTransfer:&error]);
    assert(!KartPadRetroRewindInstaller.hasPendingProfileTransfer);
    assert([KartPadRetroRewindInstaller stageFullProfileImportFromURL:zipUrl hasConflictingPending:NO error:&error] != nil);

    // Apply at cold launch.
    NSString *restoredCountry = nil;
    assert([KartPadRetroRewindInstaller applyPendingProfileTransferRestoredCountry:&restoredCountry error:&error]);
    assert([restoredCountry isEqualToString:@"US"]);
    assert(!KartPadRetroRewindInstaller.hasPendingProfileTransfer);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"NAND/title/00000001/00000002/data/setting.txt"]] isEqualToData:settingA]);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"NAND/shared2/menu/FaceLib/RFL_DB.dat"]] isEqualToData:miiA]);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"NAND/title/00010004/524d4350/data/rksys.dat"]] isEqualToData:origA]);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat"]] isEqualToData:retroA]);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRRating/RRRating.pul"]] isEqualToData:ratingA]);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRFriend/RRFriend.pul"]] isEqualToData:friendA]);
    NSArray *backups = [NSFileManager.defaultManager contentsOfDirectoryAtPath:[devB stringByAppendingPathComponent:@"ProfileBackups"] error:nil];
    assert(backups.count == 1);
    NSString *bkDir = [[devB stringByAppendingPathComponent:@"ProfileBackups"] stringByAppendingPathComponent:backups.firstObject];
    assert([[NSData dataWithContentsOfFile:[bkDir stringByAppendingPathComponent:@"setting.before"]] isEqualToData:settingB]);
    assert([[NSData dataWithContentsOfFile:[bkDir stringByAppendingPathComponent:@"original.before"]] isEqualToData:origB]);

    // --- Part 2: Retro Rewind Mods (#617) ---
    assert([[KartPadRetroRewindInstaller retroRewindModsMenuDetail] isEqualToString:@"Off"]);
    NSString *modFolder = [base stringByAppendingPathComponent:@"CoolCharacterMod"];
    NSString *courseDir = [modFolder stringByAppendingPathComponent:@"ShadowOverFunky/Scene/Model/Driver"];
    [NSFileManager.defaultManager createDirectoryAtPath:courseDir withIntermediateDirectories:YES attributes:nil error:nil];
    assert([[@"SZS_BYTES" dataUsingEncoding:NSUTF8StringEncoding]
        writeToFile:[courseDir stringByAppendingPathComponent:@"fk-8.brres"] atomically:YES]);
    assert([[@"BRRES_BYTES" dataUsingEncoding:NSUTF8StringEncoding]
        writeToFile:[modFolder stringByAppendingPathComponent:@"FunkyKong-8.brres"] atomically:YES]);
    assert([[@"ignore me" dataUsingEncoding:NSUTF8StringEncoding]
        writeToFile:[modFolder stringByAppendingPathComponent:@"README.txt"] atomically:YES]);

    error = nil;
    NSDictionary *imported = [KartPadRetroRewindInstaller importRetroRewindModFromURL:[NSURL fileURLWithPath:modFolder] error:&error];
    assert(imported != nil && error == nil);
    assert([imported[@"mod"][@"files"] unsignedIntegerValue] == 2);
    assert([imported[@"mod"][@"hasDisc"] boolValue] && [imported[@"mod"][@"hasByName"] boolValue]);
    assert([[KartPadRetroRewindInstaller retroRewindModsMenuDetail] isEqualToString:@"On · 1 of 1 mod"]);

    // Verify generated kartpad-mods.xml mounts disc/ and /patches with create="true" (#617).
    NSString *xmlPath = [[KartPadRetroRewindInstaller retroRewindModsRootPath] stringByAppendingPathComponent:@"riivolution/kartpad-mods.xml"];
    NSString *xml = [NSString stringWithContentsOfFile:xmlPath encoding:NSUTF8StringEncoding error:nil];
    assert([xml containsString:@"disc=\"/\" recursive=\"true\" create=\"true\""]);
    assert([xml containsString:@"disc=\"/patches\""] && [xml containsString:@"byname\" recursive=\"true\" create=\"true\""]);

    // Verify Config.toml overlay_roots mounts ONLY for Retro Rewind and clears for Original.
    assert([KartPadRetroRewindInstaller syncRetroRewindModsForRetroRewindSelected:YES error:&error]);
    NSString *cfgPath = [devB stringByAppendingPathComponent:@"Config.toml"];
    NSString *cfgRetro = [NSString stringWithContentsOfFile:cfgPath encoding:NSUTF8StringEncoding error:nil];
    assert([cfgRetro containsString:@"overlay_roots = [\"RetroRewindMods\", \"RetroRewind/RetroRewind6\"]"]);
    assert([KartPadRetroRewindInstaller syncRetroRewindModsForRetroRewindSelected:NO error:&error]);
    NSString *cfgOrig = [NSString stringWithContentsOfFile:cfgPath encoding:NSUTF8StringEncoding error:nil];
    assert(![cfgOrig containsString:@"overlay_roots"]);

    // Verify executable code patches (.pul and Riivolution <memory>) are cleanly rejected.
    NSString *codeFolder = [base stringByAppendingPathComponent:@"CodeMod"];
    [NSFileManager.defaultManager createDirectoryAtPath:codeFolder withIntermediateDirectories:YES attributes:nil error:nil];
    assert([[@"CODE" dataUsingEncoding:NSUTF8StringEncoding]
        writeToFile:[codeFolder stringByAppendingPathComponent:@"Code.pul"] atomically:YES]);
    error = nil;
    assert([KartPadRetroRewindInstaller importRetroRewindModFromURL:[NSURL fileURLWithPath:codeFolder] error:&error] == nil);
    assert([error.localizedDescription containsString:@"executable code patches"]);

    NSString *xmlMemFolder = [base stringByAppendingPathComponent:@"XmlMemMod"];
    [NSFileManager.defaultManager createDirectoryAtPath:xmlMemFolder withIntermediateDirectories:YES attributes:nil error:nil];
    assert([[@"<wiidisc><patch id=\"p\"><memory offset=\"0x80000000\" value=\"00000000\"/></patch></wiidisc>" dataUsingEncoding:NSUTF8StringEncoding]
        writeToFile:[xmlMemFolder stringByAppendingPathComponent:@"patch.xml"] atomically:YES]);
    error = nil;
    assert([KartPadRetroRewindInstaller importRetroRewindModFromURL:[NSURL fileURLWithPath:xmlMemFolder] error:&error] == nil);
    assert([error.localizedDescription containsString:@"executable code patches"]);

    // Toggle mod off & remove all.
    NSString *modId = imported[@"mod"][@"id"];
    assert([KartPadRetroRewindInstaller setRetroRewindModId:modId enabled:NO error:&error]);
    assert([[KartPadRetroRewindInstaller retroRewindModsMenuDetail] isEqualToString:@"On · 0 of 1 mod"]);
    assert([KartPadRetroRewindInstaller removeAllRetroRewindMods:&error] == 1);
    assert([[KartPadRetroRewindInstaller retroRewindModsMenuDetail] isEqualToString:@"Off"]);

    // A track name edit is mounted at the exact disc path and never replaces the installed file.
    auto bytes = retro_fixture::Fixtures().first;
    NSData *original = [NSData dataWithBytes:bytes.data() length:bytes.size()];
    NSString *configPath = @"RetroRewind/RetroRewind6/Binaries/ConfigRT.pul";
    WriteFile(devB, configPath, original);
    WriteFile(devB, @"RetroRewind/RetroRewind6/version.txt", [@"6.13.5" dataUsingEncoding:NSUTF8StringEncoding]);
    const retro_fixture::Bytes label{0,'R',0,'e',0,'t',0,'r',0,'o'};
    auto name = std::search(bytes.begin(), bytes.end(), label.begin(), label.end());
    assert(name != bytes.end());
    name[1] = 'M';
    NSData *edit = [NSData dataWithBytes:bytes.data() length:bytes.size()];
    NSString *names = [base stringByAppendingPathComponent:@"Names"];
    WriteFile(names, @"Binaries/configRT.pul", edit);
    error = nil;
    NSDictionary *namesMod = [KartPadRetroRewindInstaller importRetroRewindModFromURL:[NSURL fileURLWithPath:names] error:&error];
    assert(namesMod && !error);
    NSString *stagedConfig = [[KartPadRetroRewindInstaller retroRewindModsRootPath] stringByAppendingPathComponent:
        [NSString stringWithFormat:@"packs/%@/disc/Binaries/ConfigRT.pul", namesMod[@"mod"][@"id"]]];
    assert([[NSData dataWithContentsOfFile:stagedConfig] isEqualToData:edit]);
    assert([[NSData dataWithContentsOfFile:[devB stringByAppendingPathComponent:configPath]] isEqualToData:original]);
    NSData *previousXml = [NSData dataWithContentsOfFile:xmlPath];
    WriteFile(names, @"Race/valid.szs", edit);
    for (NSString *bad in @[@"ConfigRT.pul", @"ConfigCT.pul", @"Loader.pul", @"Other.pul"]) {
      NSString *path = [names stringByAppendingPathComponent:bad];
      WriteFile(names, bad, [@"bad" dataUsingEncoding:NSUTF8StringEncoding]);
      error = nil;
      assert(![KartPadRetroRewindInstaller importRetroRewindModFromURL:[NSURL fileURLWithPath:path] error:&error]);
      assert(error);
      assert(![KartPadRetroRewindInstaller importRetroRewindModFromURL:[NSURL fileURLWithPath:names] error:&error]);
      assert([[NSData dataWithContentsOfFile:xmlPath] isEqualToData:previousXml]);
      assert([NSFileManager.defaultManager removeItemAtPath:path error:nil]);
    }
    NSString *manifest = [[KartPadRetroRewindInstaller retroRewindModsRootPath] stringByAppendingPathComponent:@"mods.json"];
    NSString *json = [NSString stringWithContentsOfFile:manifest encoding:NSUTF8StringEncoding error:nil];
    assert([[json stringByReplacingOccurrencesOfString:@"6.13.5" withString:@"old-pack"]
        writeToFile:manifest atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    assert([[KartPadRetroRewindInstaller retroRewindModsState][@"enabledCount"] integerValue] == 0);
    assert(![KartPadRetroRewindInstaller setRetroRewindModId:namesMod[@"mod"][@"id"] enabled:YES error:&error]);
  }
  return 0;
}
'''

        with tempfile.TemporaryDirectory(prefix="kartpad-apple-profile-mods-") as temp:
            temp_path = Path(temp)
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
            (stub_inc / "mz_zip_rw.h").write_text(mz_rw_stub)

            test_mm = temp_path / "test_profile_mods.mm"
            test_mm.write_text(harness)
            exe = temp_path / "test_profile_mods"
            subprocess.run([
                "xcrun", "clang++", "-std=c++20", "-fobjc-arc", "-Wall", "-Wextra",
                "-DKARTPAD_TEST_SUPPORT_ROOT_ENV=1",
                "-framework", "Foundation",
                "-I", str(stub_inc),
                "-I", str(ROOT / "apple/ios"),
                "-I", str(ROOT / "runtime/include"),
                "-I", str(ROOT / "runtime/tests"),
                str(ROOT / "apple/ios/KartPadRetroRewindInstaller.mm"),
                str(ROOT / "runtime/src/retro_rewind/archive_path.cpp"),
                str(ROOT / "runtime/src/retro_rewind/archive_scan.cpp"),
                str(test_mm),
                "-o", str(exe),
            ], check=True)
            work = temp_path / "work"
            work.mkdir()
            subprocess.run([str(exe), str(work)], check=True)

    def test_ios_and_mac_ui_wiring_for_profile_transfer_and_mods(self) -> None:
        overlay = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        self.assertIn("Transfer Full Profile…", overlay)
        self.assertIn("showProfileTransferManager", overlay)
        self.assertIn("applyPendingProfileTransferRestoredCountry:", overlay)
        self.assertIn("Retro Rewind Mods…", overlay)
        self.assertIn("showRetroRewindModsManager", overlay)
        self.assertIn("syncRetroRewindModsForRetroRewindSelected:", overlay)

        mac_settings = (ROOT / "apple/macos/KartPadMacSettings.inc.mm").read_text()
        mac_shell = (ROOT / "apple/macos/KartPadMacShell.mm").read_text()
        self.assertIn("Open Retro Rewind Mods Folder", mac_settings)
        self.assertIn("showRetroRewindModsFolder:", mac_shell)


if __name__ == "__main__":
    unittest.main()
