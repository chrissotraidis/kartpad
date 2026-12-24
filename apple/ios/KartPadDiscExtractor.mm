#import "KartPadDiscExtractor.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cstring>
#include <filesystem>
#include <memory>
#include <optional>
#include <string>

#include "Common/CommonTypes.h"
#include "DiscIO/DiscExtractor.h"
#include "DiscIO/Filesystem.h"
#include "DiscIO/Volume.h"

namespace fs = std::filesystem;

namespace IOS::ES {
void KartPadSetUserCommonKey(const std::array<u8, 16>& key);
}

namespace {

NSError *KartPadExtractionError(NSInteger code, NSString *message) {
  return [NSError errorWithDomain:@"dev.kartpad.disc-extraction"
                             code:code
                         userInfo:@{NSLocalizedDescriptionKey : message}];
}

// KartPad does not include console keys. Reading an encrypted Wii disc image
// needs the user's own 16-byte Wii common key, saved as common-key.bin in
// On My iPhone/iPad > KartPad. Importing already-extracted game files does not.
BOOL KartPadLoadUserCommonKey(NSError **error) {
  NSString *documents = NSSearchPathForDirectoriesInDomains(
      NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
  NSString *path = [documents stringByAppendingPathComponent:@"common-key.bin"];
  NSDictionary<NSFileAttributeKey, id> *attrs =
      [NSFileManager.defaultManager attributesOfItemAtPath:path error:nil];
  NSData *data = (attrs != nil &&
                  [attrs[NSFileType] isEqualToString:NSFileTypeRegular] &&
                  [attrs fileSize] == 16)
      ? [NSData dataWithContentsOfFile:path] : nil;
  if (data.length != 16) {
    if (error != nullptr) {
      *error = KartPadExtractionError(
          7, @"Disc images need the common key from your own Wii (common-key.bin, "
             @"saved in On My iPhone/iPad > KartPad). Without one, use Dolphin's "
             @"Extract Entire Disc on a computer and import that folder instead; "
             @"it needs no key.");
    }
    return NO;
  }
  std::array<u8, 16> key{};
  std::memcpy(key.data(), data.bytes, key.size());
  IOS::ES::KartPadSetUserCommonKey(key);
  return YES;
}

void KartPadReportExtractionProgress(KartPadDiscExtractionProgress progress,
                                    NSString *status, double fraction) {
  if (progress == nil) return;
  dispatch_async(dispatch_get_main_queue(), ^{
    progress(status, std::clamp(fraction, 0.0, 1.0));
  });
}

constexpr unsigned kKartPadMaxDiscExportDepth = 64;
constexpr u64 kKartPadMaxDiscExportEntries = 100'000;
constexpr u64 kKartPadMaxDiscExportBytes = 8ULL * 1024 * 1024 * 1024;
constexpr u64 kKartPadDiscExportReserveBytes = 64ULL * 1024 * 1024;

struct CheckedExportContext {
  u64 totalExpected = 1;
  u64 entriesExported = 0;
  u64 bytesExported = 0;
  KartPadDiscExtractionProgress progress = nil;
};

bool IsValidDiscEntryName(const std::string& rawName) {
  if (rawName.empty() || rawName.find('\0') != std::string::npos ||
      rawName.find('/') != std::string::npos ||
      rawName.find('\\') != std::string::npos) {
    return false;
  }
  const fs::path name(rawName);
  return !name.empty() && name != "." && name != ".." && name == name.filename();
}

// Dolphin's ExportDirectory logs individual failures but returns void and keeps
// visiting entries. Use a checked recursive exporter mirroring Android's
// ExportCheckedDirectory with depth, entry-count, and cumulative byte caps.
bool ExportCheckedDirectory(const DiscIO::Volume& volume,
                            const DiscIO::Partition& partition,
                            const DiscIO::FileInfo& directory,
                            const fs::path& destination,
                            const std::string& relativePrefix,
                            CheckedExportContext& ctx,
                            unsigned depth = 0) {
  if (depth > kKartPadMaxDiscExportDepth) return false;
  std::error_code error;
  fs::create_directories(destination, error);
  if (error) return false;
  for (const auto& entry : directory) {
    if (ctx.entriesExported >= kKartPadMaxDiscExportEntries) return false;
    const std::string rawName = entry.GetName();
    if (!IsValidDiscEntryName(rawName)) return false;
    ctx.entriesExported += 1;
    const fs::path path = destination / fs::path(rawName);
    const std::string relativePath = relativePrefix.empty()
        ? rawName : (relativePrefix + "/" + rawName);
    if (entry.IsDirectory()) {
      if (!ExportCheckedDirectory(volume, partition, entry, path, relativePath,
                                  ctx, depth + 1)) {
        return false;
      }
    } else {
      const u64 declaredSize = entry.GetSize();
      if (declaredSize > kKartPadMaxDiscExportBytes ||
          ctx.bytesExported > kKartPadMaxDiscExportBytes - declaredSize) {
        return false;
      }
      if (!DiscIO::ExportFile(volume, partition, &entry, path.string())) {
        return false;
      }
      std::error_code sizeError;
      const u64 actualSize = fs::file_size(path, sizeError);
      if (sizeError || actualSize > kKartPadMaxDiscExportBytes ||
          ctx.bytesExported > kKartPadMaxDiscExportBytes - actualSize) {
        return false;
      }
      ctx.bytesExported += actualSize;
    }
    if (ctx.progress != nil &&
        (ctx.entriesExported == ctx.totalExpected || ctx.entriesExported % 16 == 0)) {
      const double fraction = 0.10 + 0.85 *
          static_cast<double>(ctx.entriesExported) /
          static_cast<double>(ctx.totalExpected);
      NSString *status = relativePath.empty()
          ? @"Extracting game files" : @(relativePath.c_str());
      KartPadReportExtractionProgress(ctx.progress, status, fraction);
    }
  }
  return true;
}

}  // namespace

@implementation KartPadDiscExtractor

+ (BOOL)extractImageAtPath:(NSString *)imagePath
               toDirectory:(NSString *)destination
                   progress:(KartPadDiscExtractionProgress)progress
                      error:(NSError **)error {
  KartPadReportExtractionProgress(progress, @"Opening disc image", 0.0);
  if (!KartPadLoadUserCommonKey(error)) {
    return NO;
  }
  std::unique_ptr<DiscIO::Volume> volume =
      DiscIO::CreateVolume(imagePath.fileSystemRepresentation);
  if (!volume) {
    if (error != nullptr) {
      *error = KartPadExtractionError(1, @"Dolphin could not open the disc image.");
    }
    return NO;
  }

  const DiscIO::Partition partition = volume->GetGamePartition();
  const DiscIO::FileSystem *filesystem = volume->GetFileSystem(partition);
  if (!filesystem || !filesystem->IsValid()) {
    if (error != nullptr) {
      *error = KartPadExtractionError(
          2, @"Dolphin could not read the game filesystem. Check that common-key.bin "
             @"is the correct Wii common key.");
    }
    return NO;
  }

  const std::string gameID = volume->GetGameID(partition);
  const std::optional<u16> revision = volume->GetRevision(partition);
  if (gameID != "RMCP01" || revision != std::optional<u16>{0}) {
    if (error != nullptr) {
      *error = KartPadExtractionError(
          3, @"KartPad currently supports RMCP01 (PAL), revision 0 only.");
    }
    return NO;
  }

  const auto& discRoot = filesystem->GetRoot();
  const u64 entries = discRoot.GetTotalChildren();
  const u64 bytes = discRoot.GetTotalSize();
  if (entries > kKartPadMaxDiscExportEntries || bytes > kKartPadMaxDiscExportBytes) {
    if (error != nullptr) {
      *error = KartPadExtractionError(8, @"The disc exceeds KartPad's import limit.");
    }
    return NO;
  }

  std::error_code filesystemError;
  const fs::path root = destination.fileSystemRepresentation;
  fs::create_directories(root / "files", filesystemError);
  if (filesystemError) {
    if (error != nullptr) {
      *error = KartPadExtractionError(4, @"Could not create the extraction directory.");
    }
    return NO;
  }

  const auto space = fs::space(root, filesystemError);
  if (filesystemError) {
    if (error != nullptr) {
      *error = KartPadExtractionError(9, @"Available game-data storage could not be checked.");
    }
    return NO;
  }
  const u64 required = bytes + kKartPadDiscExportReserveBytes + entries * 4096ULL;
  if (space.available < required) {
    const u64 missingMiB = (required - space.available + 1024ULL * 1024ULL - 1) /
                           (1024ULL * 1024ULL);
    if (error != nullptr) {
      *error = KartPadExtractionError(
          10, [NSString stringWithFormat:
                  @"Not enough free storage to import this disc. Free at least %llu MiB more "
                  @"and try again. Your existing game data and saves are unchanged.",
                  static_cast<unsigned long long>(missingMiB)]);
    }
    return NO;
  }

  KartPadReportExtractionProgress(progress, @"Extracting system data", 0.05);
  if (!DiscIO::ExportSystemData(*volume, partition, root.string())) {
    if (error != nullptr) {
      *error = KartPadExtractionError(5, @"System-data extraction failed.");
    }
    return NO;
  }

  CheckedExportContext ctx{};
  ctx.totalExpected = std::max<u64>(1, entries);
  ctx.progress = progress;
  KartPadReportExtractionProgress(progress, @"Extracting game files", 0.10);
  if (!ExportCheckedDirectory(*volume, partition, discRoot, root / "files", "", ctx) ||
      !fs::is_regular_file(root / "files" / "rel" / "StaticR.rel")) {
    if (error != nullptr) {
      *error = KartPadExtractionError(
          6, @"Game-file extraction was incomplete. Check free storage and the selected disc image, "
             @"then try again.");
    }
    return NO;
  }

  KartPadReportExtractionProgress(progress, @"Validating extracted game data", 0.98);
  return YES;
}

@end
