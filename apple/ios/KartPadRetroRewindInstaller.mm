#import "KartPadRetroRewindInstaller.h"

#import <CommonCrypto/CommonDigest.h>
#import <TargetConditionals.h>

#include <algorithm>
#include <atomic>
#include "kartpad/retro_rewind/archive_path.h"
#include "kartpad/retro_rewind/archive_scan.h"
#include "kartpad/retro_rewind/config_text.h"
#include "kartpad_retro_rewind_release.h"
#include "mz.h"
#include "mz_strm.h"
#include "mz_zip.h"
#include "mz_zip_rw.h"

namespace {

NSString *const kKartPadRetroRewindErrorDomain = @"dev.kartpad.retro-rewind";

NSError *KartPadRetroRewindError(NSInteger code, NSString *message) {
  return [NSError errorWithDomain:kKartPadRetroRewindErrorDomain code:code
                         userInfo:@{NSLocalizedDescriptionKey : message}];
}

BOOL KartPadRetroRewindFail(NSError **error, NSInteger code,
                            NSString *message) {
  if (error != nullptr) *error = KartPadRetroRewindError(code, message);
  return NO;
}

NSString *KartPadRetroRewindSupportRoot() {
#ifdef KARTPAD_TEST_SUPPORT_ROOT_ENV
  const char *overrideRoot = getenv("KARTPAD_TEST_SUPPORT_ROOT");
  if (overrideRoot != nullptr && overrideRoot[0] != '\0') {
    return [NSString stringWithUTF8String:overrideRoot];
  }
#endif
#if TARGET_OS_TV
  return [[NSSearchPathForDirectoriesInDomains(
      NSCachesDirectory, NSUserDomainMask, YES) firstObject]
      stringByAppendingPathComponent:@"KartPad"];
#else
  return [[NSHomeDirectory() stringByAppendingPathComponent:
      @"Library/Application Support"] stringByAppendingPathComponent:@"KartPad"];
#endif
}

NSString *KartPadHexDigest(const unsigned char *digest, size_t length) {
  NSMutableString *result = [NSMutableString stringWithCapacity:length * 2];
  for (size_t index = 0; index < length; ++index) {
    [result appendFormat:@"%02x", digest[index]];
  }
  return result;
}

NSString *KartPadSHA256ForLargeFile(NSString *path,
                                    KartPadRetroRewindInstallProgress progress,
                                    double progressStart, double progressEnd,
                                    NSError **error) {
  NSDictionary<NSFileAttributeKey, id> *attributes =
      [NSFileManager.defaultManager attributesOfItemAtPath:path error:error];
  if (attributes == nil) return nil;
  const uint64_t expected = [attributes fileSize];
  NSInputStream *stream = [NSInputStream inputStreamWithFileAtPath:path];
  [stream open];
  CC_SHA256_CTX context;
  CC_SHA256_Init(&context);
  // Dispatch worker threads have a much smaller stack than the main thread on
  // physical iOS devices. Keep the streaming chunk on the heap so validating a
  // multi-gigabyte archive cannot overflow that worker stack.
  NSMutableData *bufferStorage = [NSMutableData dataWithLength:1024 * 1024];
  if (bufferStorage == nil) {
    if (error != nullptr) {
      *error = KartPadRetroRewindError(
          2, @"KartPad could not allocate the Retro Rewind verification buffer.");
    }
    [stream close];
    return nil;
  }
  uint8_t *buffer = static_cast<uint8_t *>(bufferStorage.mutableBytes);
  uint64_t consumed = 0;
  int lastReportedPercent = -1;
  while (true) {
    NSInteger count = [stream read:buffer maxLength:bufferStorage.length];
    if (count < 0) {
      if (error != nullptr) {
        *error = stream.streamError ?: KartPadRetroRewindError(
            2, @"The Retro Rewind archive could not be read.");
      }
      [stream close];
      return nil;
    }
    if (count == 0) break;
    CC_SHA256_Update(&context, buffer, (CC_LONG)count);
    consumed += (uint64_t)count;
    if (progress != nil && expected > 0) {
      const double fraction = progressStart +
          (progressEnd - progressStart) * ((double)consumed / (double)expected);
      const int percent = (int)(fraction * 100.0);
      if (percent != lastReportedPercent) {
        lastReportedPercent = percent;
        progress(@"Verifying the official download…", fraction);
      }
    }
  }
  [stream close];
  unsigned char digest[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256_Final(digest, &context);
  return KartPadHexDigest(digest, sizeof(digest));
}

NSArray<NSString *> *KartPadSafeArchiveComponents(const char *nameBytes,
                                                   size_t nameLength,
                                                   NSString **decodedName,
                                                   kartpad::retro_rewind::ArchiveMemberPath
                                                       *portablePath,
                                                   NSError **error) {
  const std::string_view bytes{nameBytes, nameLength};
  const kartpad::retro_rewind::ArchiveMemberPath validated =
      kartpad::retro_rewind::ValidateArchiveMemberPath(bytes);
  NSString *name = [[NSString alloc] initWithBytes:nameBytes
                                            length:nameLength
                                          encoding:NSUTF8StringEncoding];
  if (!validated || name == nil) {
    KartPadRetroRewindFail(error, 3,
        [NSString stringWithFormat:@"The archive contains an unsafe path: %@",
                                   name ?: @"(invalid)"]);
    return nil;
  }
  if (decodedName != nullptr) *decodedName = name;
  if (portablePath != nullptr) *portablePath = validated;

  NSMutableArray<NSString *> *parts =
      [NSMutableArray arrayWithCapacity:validated.components.size()];
  for (const std::string& component : validated.components) {
    NSString *part = [[NSString alloc] initWithBytes:component.data()
                                              length:component.size()
                                            encoding:NSUTF8StringEncoding];
    if (part == nil) {
      KartPadRetroRewindFail(error, 3,
          [NSString stringWithFormat:@"The archive contains an unsafe path: %@",
                                     name ?: @"(invalid)"]);
      return nil;
    }
    [parts addObject:part];
  }
  return parts;
}

void KartPadRecoverRetroRewindInstall() {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *supportRoot = KartPadRetroRewindSupportRoot();
  NSString *installed = [supportRoot stringByAppendingPathComponent:@"RetroRewind"];
  NSArray<NSString *> *entries =
      [files contentsOfDirectoryAtPath:supportRoot error:nil] ?: @[];
  NSMutableArray<NSString *> *rollbacks = [NSMutableArray array];
  for (NSString *entry in entries) {
    NSString *path = [supportRoot stringByAppendingPathComponent:entry];
    if ([entry hasPrefix:@"RetroRewind.import-"]) {
      [files removeItemAtPath:path error:nil];
    } else if ([entry hasPrefix:@"RetroRewind.rollback-"]) {
      [rollbacks addObject:entry];
    }
  }
  [rollbacks sortUsingSelector:@selector(compare:)];
  if (![files fileExistsAtPath:installed] && rollbacks.count == 1) {
    [files moveItemAtPath:[supportRoot stringByAppendingPathComponent:
                              rollbacks.firstObject]
                    toPath:installed error:nil];
  }
}

void KartPadRemoveRetroRewindRollbacks() {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *supportRoot = KartPadRetroRewindSupportRoot();
  for (NSString *entry in
       [files contentsOfDirectoryAtPath:supportRoot error:nil] ?: @[]) {
    if ([entry hasPrefix:@"RetroRewind.rollback-"]) {
      [files removeItemAtPath:[supportRoot stringByAppendingPathComponent:entry]
                        error:nil];
    }
  }
}

BOOL KartPadCopyRetroSaveTree(NSString *source, NSString *destination,
                             NSError **error) {
  NSFileManager *files = NSFileManager.defaultManager;
  NSDictionary *attributes = [files attributesOfItemAtPath:source error:error];
  if (attributes == nil) return NO;
  NSString *type = attributes[NSFileType];
  if ([type isEqualToString:NSFileTypeDirectory]) {
    if (![files createDirectoryAtPath:destination withIntermediateDirectories:NO
                          attributes:nil error:error]) return NO;
    NSArray *entries = [files contentsOfDirectoryAtPath:source error:error];
    if (entries == nil) return NO;
    for (NSString *entry in entries) {
      if (!KartPadCopyRetroSaveTree([source stringByAppendingPathComponent:entry],
              [destination stringByAppendingPathComponent:entry], error)) return NO;
    }
    return YES;
  }
  if (![type isEqualToString:NSFileTypeRegular])
    return KartPadRetroRewindFail(error, 35, @"The existing Retro Rewind saves contain an unsupported file.");
  if (![files copyItemAtPath:source toPath:destination error:error]) return NO;
  if (![files contentsEqualAtPath:source andPath:destination])
    return KartPadRetroRewindFail(error, 36, @"The Retro Rewind save copy could not be verified.");
  return YES;
}

BOOL KartPadPreserveRetroRewindSaves(NSString *installedParent,
                                    NSString *stageParent, NSError **error) {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *parent = [installedParent stringByAppendingPathComponent:@"riivolution"];
  NSError *readError = nil;
  NSDictionary *attributes = [files attributesOfItemAtPath:parent error:&readError];
  if (attributes == nil && [readError.domain isEqualToString:NSCocoaErrorDomain] &&
      (readError.code == NSFileNoSuchFileError || readError.code == NSFileReadNoSuchFileError)) return YES;
  if (attributes == nil) { if (error) *error = readError; return NO; }
  if (![attributes[NSFileType] isEqualToString:NSFileTypeDirectory])
    return KartPadRetroRewindFail(error, 35, @"The existing Retro Rewind save folder is invalid.");
  NSString *source = [parent stringByAppendingPathComponent:@"save"];
  readError = nil;
  attributes = [files attributesOfItemAtPath:source error:&readError];
  if (attributes == nil && [readError.domain isEqualToString:NSCocoaErrorDomain] &&
      (readError.code == NSFileNoSuchFileError || readError.code == NSFileReadNoSuchFileError)) return YES;
  if (attributes == nil) { if (error) *error = readError; return NO; }
  if (![attributes[NSFileType] isEqualToString:NSFileTypeDirectory])
    return KartPadRetroRewindFail(error, 35, @"The existing Retro Rewind save folder is invalid.");
  NSString *destination = [stageParent stringByAppendingPathComponent:@"riivolution"];
  if (![files createDirectoryAtPath:destination withIntermediateDirectories:NO
                        attributes:nil error:error]) return NO;
  return KartPadCopyRetroSaveTree(source,
      [destination stringByAppendingPathComponent:@"save"], error);
}

// Player music beside the pack (RetroRewind6/MyStuff) is copied into the
// staged pack's own, normally empty, MyStuff folder.
BOOL KartPadPreserveRetroRewindMusic(NSString *installedParent,
                                     NSString *stageParent, NSError **error) {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *pack = [NSString stringWithUTF8String:KARTPAD_RR_ROOT];
  NSString *source = [[installedParent stringByAppendingPathComponent:pack]
      stringByAppendingPathComponent:@"MyStuff"];
  NSDictionary *attributes = [files attributesOfItemAtPath:source error:nil];
  if (attributes == nil) return YES;
  if (![attributes[NSFileType] isEqualToString:NSFileTypeDirectory])
    return KartPadRetroRewindFail(error, 37, @"The existing Retro Rewind music folder is invalid.");
  NSString *destination = [[stageParent stringByAppendingPathComponent:pack]
      stringByAppendingPathComponent:@"MyStuff"];
  if (![files fileExistsAtPath:destination] &&
      ![files createDirectoryAtPath:destination withIntermediateDirectories:NO
                         attributes:nil error:error]) return NO;
  NSArray *entries = [files contentsOfDirectoryAtPath:source error:error];
  if (entries == nil) return NO;
  for (NSString *entry in entries) {
    NSString *target = [destination stringByAppendingPathComponent:entry];
    NSDictionary *existing = [files attributesOfItemAtPath:target error:nil];
    if (existing != nil) {
      if (![existing[NSFileType] isEqualToString:NSFileTypeRegular] ||
          ![files removeItemAtPath:target error:error]) {
        return error != nullptr && *error != nil ? NO :
            KartPadRetroRewindFail(error, 37, @"The Retro Rewind music could not be preserved.");
      }
    }
    if (!KartPadCopyRetroSaveTree([source stringByAppendingPathComponent:entry], target, error))
      return NO;
  }
  return YES;
}

BOOL KartPadIsRetroMusicName(NSString *name) {
  static NSRegularExpression *pattern = [NSRegularExpression
      regularExpressionWithPattern:@"^[A-Za-z0-9][A-Za-z0-9_.-]{0,79}\\.brstm$"
                           options:NSRegularExpressionCaseInsensitive error:nil];
  return name.length > 0 &&
      [pattern numberOfMatchesInString:name options:0 range:NSMakeRange(0, name.length)] == 1;
}

constexpr uint64_t kKartPadMaxMusicBytes = 64ull << 20;

// Returns NO for a name or file that isn't Retro Rewind music.
BOOL KartPadWriteRetroMusic(NSString *directory, NSString *name, NSData *data) {
  if (!KartPadIsRetroMusicName(name) || data.length < 4 ||
      data.length > kKartPadMaxMusicBytes || memcmp(data.bytes, "RSTM", 4) != 0) return NO;
  NSString *target = [directory stringByAppendingPathComponent:name];
  NSDictionary *existing = [NSFileManager.defaultManager attributesOfItemAtPath:target error:nil];
  if (existing != nil && ![existing[NSFileType] isEqualToString:NSFileTypeRegular]) return NO;
  return [data writeToFile:target options:NSDataWritingAtomic error:nil];
}

BOOL KartPadFileMatches(NSString *path, uint64_t expectedBytes,
                        const char *expectedHash, NSError **error) {
  NSDictionary<NSFileAttributeKey, id> *attributes =
      [NSFileManager.defaultManager attributesOfItemAtPath:path error:error];
  if (attributes == nil || [attributes fileSize] != expectedBytes) return NO;
  NSString *hash = KartPadSHA256ForLargeFile(path, nil, 0, 0, error);
  return hash != nil &&
      [hash isEqualToString:[NSString stringWithUTF8String:expectedHash]];
}

constexpr NSUInteger kKartPadMaxMusicEntries = 4096;
constexpr uint64_t kKartPadMaxMusicTotalBytes = 2ULL * 1024ULL * 1024ULL * 1024ULL;
constexpr NSUInteger kKartPadMaxArchiveDepth = 64;

// Purely lexical path standardization: unlike NSString.stringByStandardizingPath,
// NSURL.standardizedURL does NOT strip "/private" only when the target already exists
// on disk, preventing false containment mismatches between an existing staging root and
// a not-yet-created destination file.
NSString * _Nullable KartPadLexicalStandardizedPath(NSString *path) {
  if (path.length == 0) return nil;
  return [NSURL fileURLWithPath:path].standardizedURL.path;
}

NSString * _Nullable KartPadLexicalPrefix(NSString *dirPath) {
  NSString *std = KartPadLexicalStandardizedPath(dirPath);
  if (std == nil) return nil;
  return [std hasSuffix:@"/"] ? std : [std stringByAppendingString:@"/"];
}

BOOL KartPadStringHasNul(NSString *value) {
  if (value == nil) return NO;
  const unichar nul = 0;
  NSString *nulString = [NSString stringWithCharacters:&nul length:1];
  return [value rangeOfString:nulString].location != NSNotFound;
}

BOOL KartPadBytesHaveNul(const char *bytes, size_t length) {
  return bytes != nullptr && memchr(bytes, '\0', length) != nullptr;
}

BOOL KartPadURLIsSymlink(NSURL *url) {
  if (url == nil) return NO;
  NSNumber *isSymlink = nil;
  [url getResourceValue:&isSymlink forKey:NSURLIsSymbolicLinkKey error:nil];
  if (isSymlink.boolValue) return YES;
  NSDictionary<NSFileAttributeKey, id> *attrs =
      [NSFileManager.defaultManager attributesOfItemAtPath:url.path error:nil];
  return [attrs[NSFileType] isEqualToString:NSFileTypeSymbolicLink];
}

BOOL KartPadIsValidModId(NSString *modId) {
  if (![modId isKindOfClass:NSString.class] || modId.length == 0 || modId.length > 64) {
    return NO;
  }
  for (NSUInteger i = 0; i < modId.length; ++i) {
    unichar c = [modId characterAtIndex:i];
    BOOL allowed = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                   (c >= '0' && c <= '9') || c == '_' || c == '-';
    if (!allowed) return NO;
  }
  return YES;
}

// Reads the current ZIP entry into memory strictly bounded by maxBytes.
// Under real minizip-ng (MZ_ZIP_RW_H), streams in 64 KiB chunks so forged
// uncompressed_size headers cannot trigger Jetsam OOM.
NSData * _Nullable KartPadReadBoundedZipEntry(void *reader,
                                              int64_t declaredUncompressedSize,
                                              uint64_t maxBytes,
                                              uint64_t *bytesReadOut = nullptr,
                                              BOOL *limitExceededOut = nullptr) {
  if (bytesReadOut != nullptr) *bytesReadOut = 0;
  if (limitExceededOut != nullptr) *limitExceededOut = NO;
  if (declaredUncompressedSize < 0 || (uint64_t)declaredUncompressedSize > maxBytes) {
    if (declaredUncompressedSize > 0 && (uint64_t)declaredUncompressedSize > maxBytes &&
        limitExceededOut != nullptr) {
      *limitExceededOut = YES;
    }
    return nil;
  }
#ifdef MZ_ZIP_RW_H
  if (mz_zip_reader_entry_open(reader) != MZ_OK) return nil;
  NSMutableData *result = [NSMutableData dataWithCapacity:(NSUInteger)std::min<uint64_t>(
      (uint64_t)declaredUncompressedSize, 65536ULL)];
  uint8_t chunk[65536];
  uint64_t totalRead = 0;
  BOOL failed = NO;
  BOOL exceeded = NO;
  while (true) {
    const int32_t readBytes = mz_zip_reader_entry_read(reader, chunk, (int32_t)sizeof(chunk));
    if (readBytes < 0) {
      failed = YES;
      break;
    }
    if (readBytes == 0) break;
    if ((uint64_t)readBytes > maxBytes - totalRead) {
      totalRead += (uint64_t)readBytes;
      exceeded = YES;
      failed = YES;
      break;
    }
    [result appendBytes:chunk length:(NSUInteger)readBytes];
    totalRead += (uint64_t)readBytes;
  }
  const int32_t closeStatus = mz_zip_reader_entry_close(reader);
  if (bytesReadOut != nullptr) *bytesReadOut = totalRead;
  if (limitExceededOut != nullptr) *limitExceededOut = exceeded;
  if (failed || closeStatus != MZ_OK) return nil;
  return result;
#else
  NSMutableData *buffer = [NSMutableData dataWithLength:(NSUInteger)declaredUncompressedSize];
  if (buffer == nil) return nil;
  if (buffer.length > 0 &&
      mz_zip_reader_entry_save_buffer(reader, buffer.mutableBytes, (int32_t)buffer.length) != MZ_OK) {
    return nil;
  }
  if (bytesReadOut != nullptr) *bytesReadOut = buffer.length;
  return buffer;
#endif
}

// Streams the current ZIP entry directly to destPath in bounded 64 KiB chunks.
// Returns YES on success with *writtenBytesOut populated; returns NO with *limitExceededOut
// if the decompressed stream exceeded maxFileBytes or maxRemainingBytes.
BOOL KartPadStreamZipEntryToFile(void *reader,
                                 int64_t declaredUncompressedSize,
                                 NSString *destPath,
                                 uint64_t maxFileBytes,
                                 uint64_t maxRemainingBytes,
                                 uint64_t *writtenBytesOut,
                                 BOOL *limitExceededOut,
                                 NSError **error) {
  if (writtenBytesOut != nullptr) *writtenBytesOut = 0;
  if (limitExceededOut != nullptr) *limitExceededOut = NO;
  const uint64_t cap = std::min(maxFileBytes, maxRemainingBytes);
  if (declaredUncompressedSize < 0 || (uint64_t)declaredUncompressedSize > cap) {
    if (limitExceededOut != nullptr) *limitExceededOut = YES;
    return NO;
  }
#ifdef MZ_ZIP_RW_H
  if (mz_zip_reader_entry_open(reader) != MZ_OK) return NO;
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *tempPath = [destPath stringByAppendingFormat:@".part-%@", NSUUID.UUID.UUIDString];
  if (![fm createFileAtPath:tempPath contents:nil attributes:nil]) {
    mz_zip_reader_entry_close(reader);
    KartPadRetroRewindFail(error, 63, @"Could not create staging file for mod entry.");
    return NO;
  }
  NSFileHandle *handle = [NSFileHandle fileHandleForWritingAtPath:tempPath];
  if (handle == nil) {
    [fm removeItemAtPath:tempPath error:nil];
    mz_zip_reader_entry_close(reader);
    KartPadRetroRewindFail(error, 63, @"Could not open staging file for mod entry.");
    return NO;
  }
  uint8_t chunk[65536];
  uint64_t totalWritten = 0;
  BOOL failed = NO;
  BOOL exceeded = NO;
  NSError *writeErr = nil;
  @try {
    while (true) {
      const int32_t readBytes = mz_zip_reader_entry_read(reader, chunk, (int32_t)sizeof(chunk));
      if (readBytes < 0) {
        failed = YES;
        break;
      }
      if (readBytes == 0) break;
      if ((uint64_t)readBytes > cap - totalWritten) {
        exceeded = YES;
        failed = YES;
        break;
      }
      NSData *slice = [[NSData alloc] initWithBytesNoCopy:chunk
                                                   length:(NSUInteger)readBytes
                                             freeWhenDone:NO];
      if (![handle writeData:slice error:&writeErr]) {
        failed = YES;
        break;
      }
      totalWritten += (uint64_t)readBytes;
    }
  } @finally {
    [handle closeFile];
  }
  const int32_t closeStatus = mz_zip_reader_entry_close(reader);
  if (failed || closeStatus != MZ_OK) {
    [fm removeItemAtPath:tempPath error:nil];
    if (exceeded && limitExceededOut != nullptr) *limitExceededOut = YES;
    if (writeErr != nil && error != nullptr) *error = writeErr;
    return NO;
  }
  if ([fm fileExistsAtPath:destPath]) {
    [fm removeItemAtPath:destPath error:nil];
  }
  if (![fm moveItemAtPath:tempPath toPath:destPath error:error]) {
    [fm removeItemAtPath:tempPath error:nil];
    return NO;
  }
  if (writtenBytesOut != nullptr) *writtenBytesOut = totalWritten;
  return YES;
#else
  NSData *data = KartPadReadBoundedZipEntry(reader, declaredUncompressedSize, cap);
  if (data == nil) return NO;
  if (![data writeToFile:destPath options:NSDataWritingAtomic error:error]) return NO;
  if (writtenBytesOut != nullptr) *writtenBytesOut = data.length;
  return YES;
#endif
}

}  // namespace

// Each archive is scanned independently, so duplicates within either archive remain errors.
// Replacements are allowed only in this installation's private staging tree.
static BOOL KartPadExtractRetroArchive(NSString *archivePath, NSString *stageRoot,
    uint64_t maximumBytes, BOOL allowReplacement,
    KartPadRetroRewindInstallProgress progress, NSError **error) {
  NSFileManager *files = NSFileManager.defaultManager;
  NSError *workError = nil;
  void *reader = nullptr;
  kartpad::retro_rewind::ArchiveScan archiveScan{
      KARTPAD_RR_ROOT, 10000, maximumBytes};
  if (workError == nil) {
    reader = mz_zip_reader_create();
    if (reader == nullptr ||
        mz_zip_reader_open_file(reader, archivePath.fileSystemRepresentation) != MZ_OK) {
      workError = KartPadRetroRewindError(23,
                                          @"The Retro Rewind ZIP could not be opened.");
    }
  }

  int32_t status = workError == nil ? mz_zip_reader_goto_first_entry(reader)
                                    : MZ_END_OF_LIST;
  while (workError == nil && status == MZ_OK) {
    mz_zip_file *info = nullptr;
    if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK ||
        info == nullptr || info->filename == nullptr) {
      workError = KartPadRetroRewindError(24,
                                          @"The ZIP directory is malformed.");
      break;
    }
    NSString *name = nil;
    kartpad::retro_rewind::ArchiveMemberPath portablePath;
    NSArray<NSString *> *parts = KartPadSafeArchiveComponents(
        info->filename, info->filename_size, &name, &portablePath, &workError);
    if (parts == nil) break;
    const auto observation = archiveScan.Observe(
        portablePath, info->uncompressed_size,
        mz_zip_attrib_is_symlink(info->external_fa,
                                 info->version_madeby) == MZ_OK,
        (info->flag & MZ_ZIP_FLAG_ENCRYPTED) != 0);
    if (!observation) {
      if (observation.error ==
          kartpad::retro_rewind::ArchiveScanError::UnsupportedEntry) {
        workError = KartPadRetroRewindError(25,
            [NSString stringWithFormat:
                @"The ZIP contains an unsupported entry: %@", name]);
      } else if (observation.error ==
                 kartpad::retro_rewind::ArchiveScanError::DuplicateEntry) {
        workError = KartPadRetroRewindError(31,
                                            @"The ZIP contains duplicate files.");
      } else {
        workError = KartPadRetroRewindError(26,
            @"The ZIP expands beyond this build's safety limits.");
      }
      break;
    }
    status = mz_zip_reader_goto_next_entry(reader);
  }
  if (workError == nil && status != MZ_END_OF_LIST) {
    workError = KartPadRetroRewindError(27,
                                        @"The ZIP directory could not be read.");
  }
  if (workError == nil && archiveScan.selected_entries() == 0) {
    workError = KartPadRetroRewindError(28,
        [NSString stringWithFormat:@"The ZIP does not contain %@.",
            [NSString stringWithUTF8String:KARTPAD_RR_ROOT]]);
  }

  uint64_t extractedBytes = 0;
  int lastExtractionPercent = -1;
  if (workError == nil) status = mz_zip_reader_goto_first_entry(reader);
  while (workError == nil && status == MZ_OK) {
    mz_zip_file *info = nullptr;
    if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK ||
        info == nullptr || info->filename == nullptr) {
      workError = KartPadRetroRewindError(29, @"A ZIP entry could not be read.");
      break;
    }
    NSString *name = nil;
    NSArray<NSString *> *parts = KartPadSafeArchiveComponents(
        info->filename, info->filename_size, &name, nullptr, &workError);
    if (parts == nil) break;
    if ([parts.firstObject isEqualToString:
            [NSString stringWithUTF8String:KARTPAD_RR_ROOT]]) {
      NSArray<NSString *> *relative =
          parts.count > 1 ? [parts subarrayWithRange:NSMakeRange(1, parts.count - 1)]
                          : @[];
      if (relative.count > 0) {
        NSString *output = stageRoot;
        for (NSString *part in relative) {
          output = [output stringByAppendingPathComponent:part];
        }
        output = KartPadLexicalStandardizedPath(output);
        NSString *safePrefix = KartPadLexicalPrefix(stageRoot);
        if (output == nil || safePrefix == nil || ![output hasPrefix:safePrefix]) {
          workError = KartPadRetroRewindError(30,
                                              @"The ZIP escaped its staging folder.");
          break;
        }
        const BOOL isDirectory =
            mz_zip_attrib_is_dir(info->external_fa, info->version_madeby) == MZ_OK;
        if (isDirectory) {
          [files createDirectoryAtPath:output withIntermediateDirectories:YES
                            attributes:nil error:&workError];
        } else {
          NSString *parent = output.stringByDeletingLastPathComponent;
          [files createDirectoryAtPath:parent withIntermediateDirectories:YES
                            attributes:nil error:&workError];
          if (workError == nil && [files fileExistsAtPath:output]) {
            NSDictionary *existing = [files attributesOfItemAtPath:output error:&workError];
            if (allowReplacement && [existing[NSFileType] isEqual:NSFileTypeRegular]) {
              [files removeItemAtPath:output error:&workError];
            } else if (workError == nil) {
              workError = KartPadRetroRewindError(31, @"The ZIP conflicts with an existing entry.");
            }
          }
          if (workError == nil &&
              mz_zip_reader_entry_save_file(reader,
                  output.fileSystemRepresentation) != MZ_OK) {
            workError = KartPadRetroRewindError(32,
                [NSString stringWithFormat:@"Could not extract %@.", name]);
          }
        }
      }
      extractedBytes += (uint64_t)info->uncompressed_size;
      if (progress != nil && archiveScan.selected_bytes() > 0) {
        const double fraction =
            0.18 + 0.77 * ((double)extractedBytes /
                           (double)archiveScan.selected_bytes());
        const int percent = (int)(fraction * 100.0);
        if (percent != lastExtractionPercent) {
          lastExtractionPercent = percent;
          progress(@"Installing Retro Rewind content…", fraction);
        }
      }
    }
    status = mz_zip_reader_goto_next_entry(reader);
  }
  if (reader != nullptr) {
    mz_zip_reader_close(reader);
    mz_zip_reader_delete(&reader);
  }
  if (workError == nil && status != MZ_END_OF_LIST) {
    workError = KartPadRetroRewindError(33,
                                        @"The ZIP extraction stopped early.");
  }
  if (workError != nil && error != nullptr) *error = workError;
  return workError == nil;
}

static BOOL KartPadDownloadRetroUpdate(NSString *destination,
    KartPadRetroRewindInstallProgress progress, NSError **error) {
  if (progress != nil) progress(@"Downloading the official Retro Rewind update…", 0.18);
  NSURL *url = [NSURL URLWithString:@KARTPAD_RR_UPDATE_URL];
  __block NSError *downloadError = nil;
  dispatch_semaphore_t completed = dispatch_semaphore_create(0);
  NSURLSessionConfiguration *configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration;
  configuration.timeoutIntervalForRequest = 60;
  configuration.timeoutIntervalForResource = 600;
  NSURLSession *session = [NSURLSession sessionWithConfiguration:configuration];
  NSURLSessionDownloadTask *task = [session downloadTaskWithURL:url
      completionHandler:^(NSURL *temporary, NSURLResponse *response, NSError *failure) {
    downloadError = failure;
    if (downloadError == nil && (temporary == nil ||
        ![response isKindOfClass:NSHTTPURLResponse.class] ||
        ![response.URL.scheme.lowercaseString isEqualToString:@"https"] ||
        ((NSHTTPURLResponse *)response).statusCode != 200)) {
      downloadError = KartPadRetroRewindError(35, @"The official update download failed.");
    }
    if (downloadError == nil) {
      [NSFileManager.defaultManager moveItemAtURL:temporary
          toURL:[NSURL fileURLWithPath:destination] error:&downloadError];
    }
    dispatch_semaphore_signal(completed);
  }];
  [task resume];
  dispatch_semaphore_wait(completed, DISPATCH_TIME_FOREVER);
  [session finishTasksAndInvalidate];
  NSDictionary *attributes = downloadError == nil ?
      [NSFileManager.defaultManager attributesOfItemAtPath:destination error:&downloadError] : nil;
  if (downloadError == nil && [attributes fileSize] != KARTPAD_RR_UPDATE_BYTES)
    downloadError = KartPadRetroRewindError(36, @"The update size does not match this build.");
  NSString *digest = downloadError == nil ?
      KartPadSHA256ForLargeFile(destination, progress, 0.18, 0.20, &downloadError) : nil;
  if (downloadError == nil && ![digest isEqualToString:@KARTPAD_RR_UPDATE_SHA256])
    downloadError = KartPadRetroRewindError(37, @"The update failed its pinned SHA-256 check.");
  if (downloadError != nil && error != nullptr) *error = downloadError;
  return downloadError == nil;
}

@implementation KartPadRetroRewindInstaller

+ (NSString *)requiredVersion {
  return [NSString stringWithUTF8String:KARTPAD_RR_VERSION];
}

// Some official packs have a version.txt that lags the release feed. The profile
// pins that exact value alongside the Code.pul and XML hashes when needed.
+ (NSString *)requiredPackVersion {
  return [NSString stringWithUTF8String:KARTPAD_RR_PACK_VERSION];
}

+ (NSURL *)officialVersionManifestURL {
  return [NSURL URLWithString:
      [NSString stringWithUTF8String:KARTPAD_RR_VERSION_MANIFEST_URL]];
}

+ (NSURL *)officialArchiveURL {
  return [NSURL URLWithString:
      [NSString stringWithUTF8String:KARTPAD_RR_ARCHIVE_URL]];
}

+ (uint64_t)officialArchiveBytes {
  return KARTPAD_RR_ARCHIVE_BYTES;
}

+ (BOOL)requiresUpdateDownload {
  return KARTPAD_RR_UPDATE_BYTES > 0;
}

+ (NSString *)installedRootPath {
  return [[[KartPadRetroRewindSupportRoot()
      stringByAppendingPathComponent:@"RetroRewind"]
      stringByAppendingPathComponent:
          [NSString stringWithUTF8String:KARTPAD_RR_ROOT]] stringByStandardizingPath];
}

+ (NSString *)installedVersion {
  NSString *version = [NSString stringWithContentsOfFile:
      [self.installedRootPath stringByAppendingPathComponent:@"version.txt"]
                                            encoding:NSUTF8StringEncoding
                                               error:nil];
  NSString *trimmed = [version
      stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
  if (trimmed.length == 0) return nil;
  return [trimmed isEqualToString:self.requiredPackVersion] ? self.requiredVersion : trimmed;
}

+ (BOOL)validateInstalledRoot:(NSString *)root error:(NSError **)error {
  BOOL directory = NO;
  if (root.length == 0 ||
      ![NSFileManager.defaultManager fileExistsAtPath:root
                                           isDirectory:&directory] ||
      !directory) {
    return KartPadRetroRewindFail(error, 10,
        [NSString stringWithFormat:@"Retro Rewind %@ is not installed.",
                                   self.requiredVersion]);
  }
  NSError *readError = nil;
  NSString *version = [NSString stringWithContentsOfFile:
      [root stringByAppendingPathComponent:@"version.txt"]
                                            encoding:NSUTF8StringEncoding
                                               error:&readError];
  if (version == nil ||
      ![[version stringByTrimmingCharactersInSet:
          NSCharacterSet.whitespaceAndNewlineCharacterSet]
          isEqualToString:self.requiredPackVersion]) {
    if (error != nullptr) {
      *error = readError ?: KartPadRetroRewindError(11,
          [NSString stringWithFormat:
              @"The installed Retro Rewind content is not version %@.",
              self.requiredVersion]);
    }
    return NO;
  }
  NSString *codePath = [root stringByAppendingPathComponent:
      [NSString stringWithUTF8String:KARTPAD_RR_CODE_PUL_PATH]];
  if (!KartPadFileMatches(codePath, KARTPAD_RR_CODE_PUL_BYTES,
                          KARTPAD_RR_CODE_PUL_SHA256, error)) {
    if (error != nullptr && *error == nil) {
      *error = KartPadRetroRewindError(12,
          @"Retro Rewind Code.pul does not match this KartPad build.");
    }
    return NO;
  }
  NSString *xmlPath = [root stringByAppendingPathComponent:
      [NSString stringWithUTF8String:KARTPAD_RR_XML_PATH]];
  if (!KartPadFileMatches(xmlPath, KARTPAD_RR_XML_BYTES,
                          KARTPAD_RR_XML_SHA256, error)) {
    if (error != nullptr && *error == nil) {
      *error = KartPadRetroRewindError(13,
          @"Retro Rewind's XML does not match this KartPad build.");
    }
    return NO;
  }
  return YES;
}

+ (BOOL)isInstalled {
  KartPadRecoverRetroRewindInstall();
  NSError *error = nil;
  BOOL valid = [self validateInstalledRoot:self.installedRootPath error:&error];
  if (valid) KartPadRemoveRetroRewindRollbacks();
  return valid;
}

+ (BOOL)installArchiveAtURL:(NSURL *)archiveURL
                   progress:(KartPadRetroRewindInstallProgress)progress
                      error:(NSError **)error {
  if (archiveURL == nil || !archiveURL.isFileURL) {
    return KartPadRetroRewindFail(error, 20,
                                  @"Choose a Retro Rewind ZIP archive.");
  }
  BOOL securityScoped = [archiveURL startAccessingSecurityScopedResource];
  NSString *archivePath = archiveURL.path;
  NSDictionary<NSFileAttributeKey, id> *attributes =
      [NSFileManager.defaultManager attributesOfItemAtPath:archivePath error:error];
  if (attributes == nil || [attributes fileSize] != KARTPAD_RR_ARCHIVE_BYTES) {
    if (securityScoped) [archiveURL stopAccessingSecurityScopedResource];
    return KartPadRetroRewindFail(error, 21,
        [NSString stringWithFormat:
            @"This ZIP is not the official base download required for Retro Rewind %@.",
            self.requiredVersion]);
  }
  NSString *archiveHash = KartPadSHA256ForLargeFile(
      archivePath, progress, 0.0, 0.18, error);
  if (archiveHash == nil ||
      ![archiveHash isEqualToString:
          [NSString stringWithUTF8String:KARTPAD_RR_ARCHIVE_SHA256]]) {
    if (securityScoped) [archiveURL stopAccessingSecurityScopedResource];
    if (error != nullptr && *error == nil) {
      *error = KartPadRetroRewindError(22,
          @"The Retro Rewind ZIP failed its pinned SHA-256 check.");
    }
    return NO;
  }

  NSFileManager *files = NSFileManager.defaultManager;
  NSString *supportRoot = KartPadRetroRewindSupportRoot();
  NSError *workError = nil;
  [files createDirectoryAtPath:supportRoot withIntermediateDirectories:YES
                    attributes:@{NSFileProtectionKey :
                        NSFileProtectionCompleteUntilFirstUserAuthentication}
                         error:&workError];
  KartPadRecoverRetroRewindInstall();
  NSString *stageParent = [supportRoot stringByAppendingPathComponent:
      [NSString stringWithFormat:@"RetroRewind.import-%@",
                                 NSUUID.UUID.UUIDString]];
  NSString *stageRoot = [stageParent stringByAppendingPathComponent:
      [NSString stringWithUTF8String:KARTPAD_RR_ROOT]];
  if (workError == nil) {
    [files createDirectoryAtPath:stageParent withIntermediateDirectories:NO
                      attributes:@{NSFileProtectionKey :
                          NSFileProtectionCompleteUntilFirstUserAuthentication}
                           error:&workError];
  }

  NSString *updatePath = [stageParent stringByAppendingPathComponent:@".update.zip"];
  if (workError == nil && KARTPAD_RR_UPDATE_BYTES > 0) {
    KartPadDownloadRetroUpdate(updatePath, progress, &workError);
  }
  if (workError == nil) {
    KartPadExtractRetroArchive(archivePath, stageRoot,
        KARTPAD_RR_MAXIMUM_EXPANDED_BYTES, NO, progress, &workError);
  }
  if (securityScoped) [archiveURL stopAccessingSecurityScopedResource];
  if (workError == nil && KARTPAD_RR_UPDATE_BYTES > 0) {
    KartPadExtractRetroArchive(updatePath, stageRoot,
        KARTPAD_RR_UPDATE_MAXIMUM_EXPANDED_BYTES, YES, progress, &workError);
    if (workError == nil) [files removeItemAtPath:updatePath error:&workError];
  }
  if (workError == nil &&
      ![self validateInstalledRoot:stageRoot error:&workError]) {
    if (workError == nil) {
      workError = KartPadRetroRewindError(34,
                                          @"The installed content is incomplete.");
    }
  }

  NSString *installedParent =
      [supportRoot stringByAppendingPathComponent:@"RetroRewind"];
  // Saves are siblings of RetroRewind6, inside the directory being replaced.
  // Copy and verify them before moving the active install; failure leaves it intact.
  if (workError == nil &&
      !KartPadPreserveRetroRewindSaves(installedParent, stageParent, &workError) &&
      workError == nil) {
    workError = KartPadRetroRewindError(36, @"The Retro Rewind saves could not be preserved.");
  }
  if (workError == nil &&
      !KartPadPreserveRetroRewindMusic(installedParent, stageParent, &workError) &&
      workError == nil) {
    workError = KartPadRetroRewindError(37, @"The Retro Rewind music could not be preserved.");
  }
  NSString *rollback = [supportRoot stringByAppendingPathComponent:
      [NSString stringWithFormat:@"RetroRewind.rollback-%@",
                                 NSUUID.UUID.UUIDString]];
  BOOL movedExisting = NO;
  if (workError == nil && [files fileExistsAtPath:installedParent]) {
    movedExisting = [files moveItemAtPath:installedParent toPath:rollback
                                    error:&workError];
  }
  if (workError == nil) {
    [files moveItemAtPath:stageParent toPath:installedParent error:&workError];
  }
  if (workError != nil && movedExisting &&
      ![files fileExistsAtPath:installedParent]) {
    [files moveItemAtPath:rollback toPath:installedParent error:nil];
  } else if (workError == nil && movedExisting) {
    [files removeItemAtPath:rollback error:nil];
  }
  if (workError != nil) {
    [files removeItemAtPath:stageParent error:nil];
    if (error != nullptr) *error = workError;
    return NO;
  }
  NSURL *installedURL = [NSURL fileURLWithPath:installedParent isDirectory:YES];
  [installedURL setResourceValue:@YES forKey:NSURLIsExcludedFromBackupKey error:nil];
  [files setAttributes:@{NSFileProtectionKey :
      NSFileProtectionCompleteUntilFirstUserAuthentication}
             ofItemAtPath:installedParent error:nil];
  KartPadRemoveRetroRewindRollbacks();
  if (progress != nil) progress(@"Retro Rewind is ready.", 1.0);
  return YES;
}

+ (NSString *)customMusicPath {
  return [self.installedRootPath stringByAppendingPathComponent:@"MyStuff"];
}

+ (NSUInteger)customMusicCount {
  NSUInteger count = 0;
  NSString *directory = self.customMusicPath;
  for (NSString *entry in [NSFileManager.defaultManager contentsOfDirectoryAtPath:directory error:nil]) {
    NSDictionary *attributes = [NSFileManager.defaultManager
        attributesOfItemAtPath:[directory stringByAppendingPathComponent:entry] error:nil];
    if ([attributes[NSFileType] isEqualToString:NSFileTypeRegular] && KartPadIsRetroMusicName(entry))
      count += 1;
  }
  return count;
}

+ (BOOL)importMusicFromURL:(NSURL *)url
                     added:(NSUInteger *)added
                   skipped:(NSUInteger *)skipped
                     error:(NSError **)error {
  *added = 0;
  *skipped = 0;
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *extension = url.pathExtension.lowercaseString;
  BOOL zip = [extension isEqualToString:@"zip"];
  if (!zip && ![extension isEqualToString:@"brstm"])
    return KartPadRetroRewindFail(error, 38, @"Choose .brstm music files or a .zip of them.");
  NSDictionary *pack = [files attributesOfItemAtPath:self.installedRootPath error:nil];
  if (![pack[NSFileType] isEqualToString:NSFileTypeDirectory])
    return KartPadRetroRewindFail(error, 38, @"Set up Retro Rewind first, then add music.");
  NSString *directory = self.customMusicPath;
  NSDictionary *existing = [files attributesOfItemAtPath:directory error:nil];
  if (existing == nil) {
    if (![files createDirectoryAtPath:directory withIntermediateDirectories:NO attributes:nil error:error])
      return NO;
  } else if (![existing[NSFileType] isEqualToString:NSFileTypeDirectory]) {
    return KartPadRetroRewindFail(error, 37, @"The Retro Rewind music folder is invalid.");
  }

  if (!zip) {
    if (KartPadURLIsSymlink(url) || KartPadStringHasNul(url.lastPathComponent) ||
        !KartPadIsRetroMusicName(url.lastPathComponent)) {
      *skipped = 1;
      return YES;
    }
    NSNumber *size = nil;
    [url getResourceValue:&size forKey:NSURLFileSizeKey error:nil];
    NSData *data = (size != nil && size.unsignedLongLongValue >= 4 &&
                    size.unsignedLongLongValue <= kKartPadMaxMusicBytes)
        ? [NSData dataWithContentsOfURL:url options:0 error:nil] : nil;
    if (KartPadWriteRetroMusic(directory, url.lastPathComponent, data)) *added = 1; else *skipped = 1;
    return YES;
  }

  if (KartPadURLIsSymlink(url)) {
    return KartPadRetroRewindFail(error, 38, @"Symbolic links are not supported.");
  }

  void *reader = mz_zip_reader_create();
  if (reader == nullptr || mz_zip_reader_open_file(reader, url.fileSystemRepresentation) != MZ_OK) {
    if (reader != nullptr) mz_zip_reader_delete(&reader);
    return KartPadRetroRewindFail(error, 38, @"That ZIP could not be opened.");
  }
  NSUInteger entryCount = 0;
  uint64_t totalBytes = 0;
  BOOL limitExceeded = NO;
  for (int32_t status = mz_zip_reader_goto_first_entry(reader); status == MZ_OK;
       status = mz_zip_reader_goto_next_entry(reader)) {
    @autoreleasepool {
      entryCount += 1;
      if (entryCount > kKartPadMaxMusicEntries) {
        limitExceeded = YES;
        break;
      }
      mz_zip_file *info = nullptr;
      if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK || info == nullptr ||
          info->filename == nullptr) {
        *skipped += 1;
        continue;
      }
      if (mz_zip_attrib_is_symlink(info->external_fa, info->version_madeby) == MZ_OK) {
        *skipped += 1;
        continue;
      }
      if (mz_zip_reader_entry_is_dir(reader) == MZ_OK) continue;
      if (KartPadBytesHaveNul(info->filename, info->filename_size)) {
        *skipped += 1;
        continue;
      }
      NSString *path = [[NSString alloc] initWithBytes:info->filename length:info->filename_size
                                              encoding:NSUTF8StringEncoding];
      if (path == nil || KartPadStringHasNul(path)) {
        *skipped += 1;
        continue;
      }
      NSString *slashPath = [path stringByReplacingOccurrencesOfString:@"\\" withString:@"/"];
      NSArray<NSString *> *rawParts = [slashPath componentsSeparatedByString:@"/"];
      NSUInteger depth = 0;
      BOOL unsafe = NO;
      for (NSString *part in rawParts) {
        if (part.length == 0) continue;
        if ([part isEqualToString:@".."]) { unsafe = YES; break; }
        depth += 1;
        if (depth > kKartPadMaxArchiveDepth) { unsafe = YES; break; }
      }
      if (unsafe) {
        *skipped += 1;
        continue;
      }
      NSString *name = slashPath.lastPathComponent;
      if ([path containsString:@"__MACOSX"] || ![name.lowercaseString hasSuffix:@".brstm"]) continue;
      if (!KartPadIsRetroMusicName(name) ||
          (info->flag & MZ_ZIP_FLAG_ENCRYPTED) != 0 ||
          info->uncompressed_size < 4 ||
          (uint64_t)info->uncompressed_size > kKartPadMaxMusicBytes) {
        *skipped += 1;
        continue;
      }
      const uint64_t entryBytes = (uint64_t)info->uncompressed_size;
      if (totalBytes > kKartPadMaxMusicTotalBytes - entryBytes) {
        limitExceeded = YES;
        break;
      }
      uint64_t readBytes = 0;
      BOOL entryLimitExceeded = NO;
      NSData *data = KartPadReadBoundedZipEntry(
          reader, info->uncompressed_size,
          std::min(kKartPadMaxMusicBytes, kKartPadMaxMusicTotalBytes - totalBytes),
          &readBytes, &entryLimitExceeded);
      totalBytes += readBytes;
      if (entryLimitExceeded || totalBytes > kKartPadMaxMusicTotalBytes) {
        limitExceeded = YES;
        break;
      }
      if (KartPadWriteRetroMusic(directory, name, data)) *added += 1; else *skipped += 1;
    }
  }
  mz_zip_reader_close(reader);
  mz_zip_reader_delete(&reader);
  if (limitExceeded) {
    return KartPadRetroRewindFail(error, 38, @"That music ZIP exceeds KartPad's file-count or size limit.");
  }
  if (*added == 0 && *skipped == 0)
    return KartPadRetroRewindFail(error, 38, @"That ZIP has no .brstm music files.");
  return YES;
}

+ (NSUInteger)removeCustomMusic {
  NSUInteger removed = 0;
  NSString *directory = self.customMusicPath;
  for (NSString *entry in [NSFileManager.defaultManager contentsOfDirectoryAtPath:directory error:nil]) {
    NSString *path = [directory stringByAppendingPathComponent:entry];
    NSDictionary *attributes = [NSFileManager.defaultManager attributesOfItemAtPath:path error:nil];
    if ([attributes[NSFileType] isEqualToString:NSFileTypeRegular] && KartPadIsRetroMusicName(entry) &&
        [NSFileManager.defaultManager removeItemAtPath:path error:nil]) removed += 1;
  }
  return removed;
}

namespace {

constexpr uint64_t kKartPadMaxTextureFileBytes = 64ULL * 1024ULL * 1024ULL;
constexpr uint64_t kKartPadMaxTextureTotalBytes = 4ULL * 1024ULL * 1024ULL * 1024ULL;
constexpr NSUInteger kKartPadMaxTextureFilesPerImport = 50000;

BOOL KartPadIsAsciiHex(NSString *value) {
  if (value.length == 0 || value.length > 16) return NO;
  for (NSUInteger i = 0; i < value.length; ++i) {
    unichar c = [value characterAtIndex:i];
    BOOL hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    if (!hex) return NO;
  }
  return YES;
}

BOOL KartPadIsPositiveDecimal(NSString *value) {
  if (value.length == 0 || value.length > 10) return NO;
  uint64_t parsed = 0;
  for (NSUInteger i = 0; i < value.length; ++i) {
    unichar c = [value characterAtIndex:i];
    if (c < '0' || c > '9') return NO;
    parsed = parsed * 10 + (uint64_t)(c - '0');
    if (parsed > UINT32_MAX) return NO;
  }
  return parsed > 0;
}

BOOL KartPadIsValidTextureStem(NSString *stem) {
  if (![stem hasPrefix:@"tex1_"]) return NO;
  NSArray<NSString *> *parts = [stem componentsSeparatedByString:@"_"];
  if (parts.count < 4 || parts.count > 6 || ![parts[0] isEqualToString:@"tex1"]) return NO;
  NSArray<NSString *> *dims = [parts[1] componentsSeparatedByString:@"x"];
  if (dims.count != 2 || !KartPadIsPositiveDecimal(dims[0]) || !KartPadIsPositiveDecimal(dims[1])) {
    return NO;
  }
  NSUInteger index = 2;
  if ([parts[index] isEqualToString:@"m"]) index += 1;
  NSUInteger remaining = parts.count - index;
  if (remaining < 2 || remaining > 4) return NO;
  if ([parts.lastObject isEqualToString:@"arb"]) {
    remaining -= 1;
    if (remaining < 2 || remaining > 3) return NO;
  }
  NSString *texHash = parts[index];
  if (![texHash isEqualToString:@"$"] && !KartPadIsAsciiHex(texHash)) return NO;
  if (remaining == 3) {
    NSString *tlutHash = parts[index + 1];
    if (![tlutHash isEqualToString:@"$"] && !KartPadIsAsciiHex(tlutHash)) return NO;
  }
  NSString *format = parts[index + remaining - 1];
  if (format.length == 0 || format.length > 4) return NO;
  for (NSUInteger i = 0; i < format.length; ++i) {
    unichar c = [format characterAtIndex:i];
    if (c < '0' || c > '9') return NO;
  }
  return YES;
}

BOOL KartPadHasValidTextureMagic(NSData *data, NSString *lowercaseExt) {
  if ([lowercaseExt isEqualToString:@"png"]) {
    static const uint8_t kPngMagic[8] = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    return data.length >= sizeof(kPngMagic) && memcmp(data.bytes, kPngMagic, sizeof(kPngMagic)) == 0;
  }
  if ([lowercaseExt isEqualToString:@"dds"]) {
    static const uint8_t kDdsMagic[4] = {0x44, 0x44, 0x53, 0x20};
    return data.length >= sizeof(kDdsMagic) && memcmp(data.bytes, kDdsMagic, sizeof(kDdsMagic)) == 0;
  }
  return NO;
}

NSString *KartPadTextureConfigPath() {
  return [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:@"Config.toml"];
}

NSString *KartPadTextureSummaryCachePath() {
  return [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:@"texture_replacements.summary"];
}

BOOL KartPadParseVideoBoolConfig(NSString *configText, NSString *targetKey, BOOL defaultValue) {
  BOOL inVideo = NO;
  BOOL value = defaultValue;
  for (NSString *rawLine in [configText componentsSeparatedByCharactersInSet:NSCharacterSet.newlineCharacterSet]) {
    NSString *trimmed = [rawLine stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if (trimmed.length == 0 || [trimmed hasPrefix:@"#"]) continue;
    if ([trimmed hasPrefix:@"["] && [trimmed hasSuffix:@"]"]) {
      NSString *section = [[trimmed substringWithRange:NSMakeRange(1, trimmed.length - 2)]
          stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
      inVideo = [section isEqualToString:@"video"];
      continue;
    }
    if (!inVideo) continue;
    NSRange eq = [trimmed rangeOfString:@"="];
    if (eq.location == NSNotFound) continue;
    NSString *key = [[trimmed substringToIndex:eq.location]
        stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if (![key isEqualToString:targetKey]) continue;
    NSString *val = [trimmed substringFromIndex:eq.location + 1];
    NSRange hash = [val rangeOfString:@"#"];
    if (hash.location != NSNotFound) val = [val substringToIndex:hash.location];
    val = [val stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if ([val isEqualToString:@"true"]) value = YES;
    else if ([val isEqualToString:@"false"]) value = NO;
  }
  return value;
}

BOOL KartPadParseTextureReplacementsConfig(NSString *configText) {
  return KartPadParseVideoBoolConfig(configText, @"texture_replacements", NO);
}

NSString *KartPadWithVideoBoolConfig(NSString *configText, NSString *targetKey, BOOL enabled) {
  NSString *value = enabled ? @"true" : @"false";
  NSString *normalizedText = [[configText stringByReplacingOccurrencesOfString:@"\r\n" withString:@"\n"]
      stringByReplacingOccurrencesOfString:@"\r" withString:@"\n"];
  NSMutableArray<NSString *> *lines = normalizedText.length == 0
      ? [NSMutableArray array]
      : [[normalizedText componentsSeparatedByString:@"\n"] mutableCopy];
  NSInteger videoHeader = -1;
  NSInteger videoEnd = (NSInteger)lines.count;
  NSInteger existingKey = -1;
  for (NSInteger i = 0; i < (NSInteger)lines.count; ++i) {
    NSString *trimmed = [lines[(NSUInteger)i] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if ([trimmed hasPrefix:@"["] && [trimmed hasSuffix:@"]"]) {
      NSString *section = [[trimmed substringWithRange:NSMakeRange(1, trimmed.length - 2)]
          stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
      if (videoHeader >= 0) {
        videoEnd = i;
        break;
      }
      if ([section isEqualToString:@"video"]) videoHeader = i;
    } else if (videoHeader >= 0) {
      NSString *uncommented = trimmed;
      if ([uncommented hasPrefix:@"#"]) {
        uncommented = [[uncommented substringFromIndex:1]
            stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
      }
      if ([uncommented hasPrefix:targetKey]) {
        NSString *rest = [[uncommented substringFromIndex:targetKey.length]
            stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
        if ([rest hasPrefix:@"="]) existingKey = i;
      }
    }
  }
  NSString *replacementLine = [NSString stringWithFormat:@"%@ = %@", targetKey, value];
  if (existingKey >= 0) {
    lines[(NSUInteger)existingKey] = replacementLine;
    return [lines componentsJoinedByString:@"\n"];
  }
  if (videoHeader >= 0) {
    NSInteger insertAt = videoEnd;
    while (insertAt > videoHeader + 1 &&
           [lines[(NSUInteger)(insertAt - 1)] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length == 0) {
      insertAt -= 1;
    }
    [lines insertObject:replacementLine atIndex:(NSUInteger)insertAt];
    return [lines componentsJoinedByString:@"\n"];
  }
  NSString *prefix = [configText stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
  if (prefix.length == 0) {
    return [NSString stringWithFormat:@"[video]\n%@\n", replacementLine];
  }
  return [NSString stringWithFormat:@"%@\n\n[video]\n%@\n", prefix, replacementLine];
}

NSString *KartPadWithTextureReplacementsConfig(NSString *configText, BOOL enabled) {
  return KartPadWithVideoBoolConfig(configText, @"texture_replacements", enabled);
}

NSString *KartPadRendererCacheRoot() {
#ifdef KARTPAD_TEST_SUPPORT_ROOT_ENV
  const char *overrideRoot = getenv("KARTPAD_TEST_SUPPORT_ROOT");
  if (overrideRoot != nullptr && overrideRoot[0] != '\0') {
    return [[NSString stringWithUTF8String:overrideRoot] stringByAppendingPathComponent:@"Cache"];
  }
#endif
  return [[NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, YES) firstObject]
      stringByAppendingPathComponent:@"KartPad"];
}

NSString *KartPadFormatCacheBytes(uint64_t bytes) {
  if (bytes == 0) return @"Empty";
  if (bytes < 1024ULL) return [NSString stringWithFormat:@"%llu B", (unsigned long long)bytes];
  if (bytes < 1024ULL * 1024ULL) {
    return [NSString stringWithFormat:@"%llu KB", (unsigned long long)((bytes + 512ULL) / 1024ULL)];
  }
  return [NSString stringWithFormat:@"%.1f MB", (double)bytes / (1024.0 * 1024.0)];
}

NSArray<NSString *> *KartPadNormalizedTextureRelativeParts(NSArray<NSString *> *rawParts) {
  if (rawParts.count == 0 || rawParts.count > kKartPadMaxArchiveDepth) return nil;
  NSUInteger start = 0;
  for (NSUInteger i = 0; i < rawParts.count; ++i) {
    NSString *part = rawParts[i];
    if (part.length == 0 || [part isEqualToString:@"."] || [part isEqualToString:@".."] ||
        [part containsString:@"/"] || [part containsString:@"\\"] || KartPadStringHasNul(part) ||
        [part.lowercaseString isEqualToString:@"__macosx"] || [part hasPrefix:@"._"]) {
      return nil;
    }
    if ([part.lowercaseString isEqualToString:@"texture_replacements"] && i + 1 < rawParts.count) {
      start = i + 1;
    }
  }
  return [rawParts subarrayWithRange:NSMakeRange(start, rawParts.count - start)];
}

NSUInteger KartPadScanTextureReplacementCount(NSString *rootPath) {
  NSFileManager *files = NSFileManager.defaultManager;
  BOOL isDir = NO;
  if (![files fileExistsAtPath:rootPath isDirectory:&isDir] || !isDir) return 0;
  NSUInteger count = 0;
  NSDirectoryEnumerator<NSString *> *enumerator = [files enumeratorAtPath:rootPath];
  for (NSString *relative in enumerator) {
    NSString *full = [rootPath stringByAppendingPathComponent:relative];
    NSDictionary *attrs = [files attributesOfItemAtPath:full error:nil];
    if (![attrs[NSFileType] isEqualToString:NSFileTypeRegular]) continue;
    BOOL isMip = NO;
    if ([KartPadRetroRewindInstaller isValidTextureReplacementFilename:relative.lastPathComponent
                                                          isSidecarMip:&isMip] && !isMip) {
      count += 1;
    }
  }
  return count;
}

void KartPadWriteTextureSummaryCache(NSString *rootPath, NSUInteger count) {
  NSDictionary *attrs = [NSFileManager.defaultManager attributesOfItemAtPath:rootPath error:nil];
  NSDate *mtime = attrs[NSFileModificationDate];
  long long epochMs = mtime ? (long long)(mtime.timeIntervalSince1970 * 1000.0) : 0;
  NSString *text = [NSString stringWithFormat:@"v1:%lu:%lld\n", (unsigned long)count, epochMs];
  [text writeToFile:KartPadTextureSummaryCachePath() atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

BOOL KartPadWriteTextureEntry(NSString *rootPath, NSArray<NSString *> *relativeParts, NSData *data) {
  if (relativeParts.count == 0 || data == nil || data.length == 0 || data.length > kKartPadMaxTextureFileBytes) {
    return NO;
  }
  NSString *filename = relativeParts.lastObject;
  if (![KartPadRetroRewindInstaller isValidTextureReplacementFilename:filename isSidecarMip:nullptr]) {
    return NO;
  }
  if (!KartPadHasValidTextureMagic(data, filename.pathExtension.lowercaseString)) {
    return NO;
  }
  NSString *target = rootPath;
  for (NSString *part in relativeParts) {
    target = [target stringByAppendingPathComponent:part];
  }
  target = KartPadLexicalStandardizedPath(target);
  NSString *safePrefix = KartPadLexicalPrefix(rootPath);
  if (target == nil || safePrefix == nil || ![target hasPrefix:safePrefix]) return NO;
  NSFileManager *files = NSFileManager.defaultManager;
  if (![files createDirectoryAtPath:target.stringByDeletingLastPathComponent
        withIntermediateDirectories:YES attributes:nil error:nil]) {
    return NO;
  }
  return [data writeToFile:target options:NSDataWritingAtomic error:nil];
}

} // namespace

+ (NSString *)textureReplacementsPath {
  return [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:@"texture_replacements"];
}

+ (BOOL)textureReplacementsEnabled {
  NSString *text = [NSString stringWithContentsOfFile:KartPadTextureConfigPath()
                                             encoding:NSUTF8StringEncoding
                                                error:nil];
  return text.length > 0 && KartPadParseTextureReplacementsConfig(text);
}

+ (BOOL)setTextureReplacementsEnabled:(BOOL)enabled error:(NSError **)error {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *support = KartPadRetroRewindSupportRoot();
  if (![files createDirectoryAtPath:support withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }
  NSString *configPath = KartPadTextureConfigPath();
  NSString *existing = [NSString stringWithContentsOfFile:configPath encoding:NSUTF8StringEncoding error:nil] ?: @"";
  NSString *updated = KartPadWithTextureReplacementsConfig(existing, enabled);
  if ([updated isEqualToString:existing]) return YES;
  return [updated writeToFile:configPath atomically:YES encoding:NSUTF8StringEncoding error:error];
}

+ (BOOL)isValidTextureReplacementFilename:(NSString *)filename isSidecarMip:(BOOL *)isSidecarMip {
  if (isSidecarMip != nullptr) *isSidecarMip = NO;
  if (filename.length == 0 || [filename containsString:@"/"] || [filename containsString:@"\\"]) return NO;
  NSString *ext = filename.pathExtension.lowercaseString;
  if (![ext isEqualToString:@"png"] && ![ext isEqualToString:@"dds"]) return NO;
  NSString *stem = filename.stringByDeletingPathExtension;
  NSRange mipRange = [stem rangeOfString:@"_mip" options:NSBackwardsSearch];
  if (mipRange.location != NSNotFound && mipRange.location > 0) {
    NSString *digits = [stem substringFromIndex:NSMaxRange(mipRange)];
    if (digits.length > 0 && digits.length <= 4) {
      BOOL allDigits = YES;
      for (NSUInteger i = 0; i < digits.length; ++i) {
        unichar c = [digits characterAtIndex:i];
        if (c < '0' || c > '9') { allDigits = NO; break; }
      }
      if (allDigits) {
        NSString *baseStem = [stem substringToIndex:mipRange.location];
        if (KartPadIsValidTextureStem(baseStem)) {
          if (isSidecarMip != nullptr) *isSidecarMip = YES;
          return YES;
        }
        return NO;
      }
    }
  }
  return KartPadIsValidTextureStem(stem);
}

+ (NSUInteger)textureReplacementCount {
  NSString *root = self.textureReplacementsPath;
  NSFileManager *files = NSFileManager.defaultManager;
  BOOL isDir = NO;
  if (![files fileExistsAtPath:root isDirectory:&isDir] || !isDir) {
    [files removeItemAtPath:KartPadTextureSummaryCachePath() error:nil];
    return 0;
  }
  NSDictionary *attrs = [files attributesOfItemAtPath:root error:nil];
  NSDate *mtime = attrs[NSFileModificationDate];
  long long expectedMs = mtime ? (long long)(mtime.timeIntervalSince1970 * 1000.0) : 0;
  NSString *cached = [NSString stringWithContentsOfFile:KartPadTextureSummaryCachePath()
                                               encoding:NSUTF8StringEncoding error:nil];
  if (cached.length > 0) {
    NSArray<NSString *> *parts = [[cached stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]
        componentsSeparatedByString:@":"];
    if (parts.count == 3 && [parts[0] isEqualToString:@"v1"] && parts[2].longLongValue == expectedMs) {
      return (NSUInteger)parts[1].integerValue;
    }
  }
  NSUInteger count = KartPadScanTextureReplacementCount(root);
  KartPadWriteTextureSummaryCache(root, count);
  return count;
}

+ (NSString *)textureReplacementsMenuDetail {
  BOOL enabled = self.textureReplacementsEnabled;
  NSString *state = enabled ? @"On" : @"Off";
  NSString *root = self.textureReplacementsPath;
  NSFileManager *files = NSFileManager.defaultManager;
  BOOL isDir = NO;
  if (![files fileExistsAtPath:root isDirectory:&isDir] || !isDir) {
    return state;
  }
  NSDictionary *attrs = [files attributesOfItemAtPath:root error:nil];
  NSDate *mtime = attrs[NSFileModificationDate];
  long long expectedMs = mtime ? (long long)(mtime.timeIntervalSince1970 * 1000.0) : 0;
  NSString *cached = [NSString stringWithContentsOfFile:KartPadTextureSummaryCachePath()
                                               encoding:NSUTF8StringEncoding error:nil];
  if (cached.length > 0) {
    NSArray<NSString *> *parts = [[cached stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]
        componentsSeparatedByString:@":"];
    if (parts.count == 3 && [parts[0] isEqualToString:@"v1"] && parts[2].longLongValue == expectedMs) {
      NSUInteger count = (NSUInteger)MAX(0, parts[1].integerValue);
      if (count == 0) return state;
      return [NSString stringWithFormat:@"%@ · %lu %@", state, (unsigned long)count,
              count == 1 ? @"texture" : @"textures"];
    }
  }
  static std::atomic<bool> sBackgroundScanActive{false};
  bool expectedFlag = false;
  if (sBackgroundScanActive.compare_exchange_strong(expectedFlag, true)) {
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
      @try {
        (void)[KartPadRetroRewindInstaller textureReplacementCount];
      } @finally {
        sBackgroundScanActive.store(false);
      }
    });
  }
  return state;
}

+ (BOOL)importTextureReplacementsFromURL:(NSURL *)url
                                   added:(NSUInteger *)added
                                 skipped:(NSUInteger *)skipped
                                   error:(NSError **)error {
  *added = 0;
  *skipped = 0;
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *destination = self.textureReplacementsPath;
  if (![files createDirectoryAtPath:destination withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }

  BOOL accessed = [url startAccessingSecurityScopedResource];
  @try {
    if (KartPadURLIsSymlink(url)) {
      return KartPadRetroRewindFail(error, 41, @"Symbolic links are not supported.");
    }
    BOOL isDirectory = NO;
    if (![files fileExistsAtPath:url.path isDirectory:&isDirectory]) {
      return KartPadRetroRewindFail(error, 41, @"The selected texture source could not be opened.");
    }

    if (isDirectory) {
      NSDirectoryEnumerator<NSString *> *enumerator = [files enumeratorAtPath:url.path];
      NSUInteger entryCount = 0;
      NSUInteger totalImported = 0;
      uint64_t totalBytes = 0;
      BOOL limitExceeded = NO;
      for (NSString *relative in enumerator) {
        @autoreleasepool {
          entryCount += 1;
          if (entryCount > kKartPadMaxTextureFilesPerImport) {
            limitExceeded = YES;
            break;
          }
          NSString *sourcePath = [url.path stringByAppendingPathComponent:relative];
          NSURL *sourceURL = [NSURL fileURLWithPath:sourcePath];
          if (KartPadURLIsSymlink(sourceURL)) {
            [enumerator skipDescendants];
            *skipped += 1;
            continue;
          }
          NSDictionary *attrs = [files attributesOfItemAtPath:sourcePath error:nil];
          NSString *fileType = attrs[NSFileType];
          NSArray<NSString *> *rawParts = relative.pathComponents;
          if ([fileType isEqualToString:NSFileTypeDirectory]) {
            if (rawParts.count >= kKartPadMaxArchiveDepth) [enumerator skipDescendants];
            continue;
          }
          if (![fileType isEqualToString:NSFileTypeRegular]) continue;
          if (rawParts.count > kKartPadMaxArchiveDepth || KartPadStringHasNul(relative)) {
            *skipped += 1;
            continue;
          }
          NSArray<NSString *> *normalized = KartPadNormalizedTextureRelativeParts(rawParts);
          if (normalized == nil) { *skipped += 1; continue; }
          BOOL isMip = NO;
          if (![self isValidTextureReplacementFilename:normalized.lastObject isSidecarMip:&isMip]) {
            *skipped += 1;
            continue;
          }
          NSNumber *sizeNum = nil;
          [sourceURL getResourceValue:&sizeNum forKey:NSURLFileSizeKey error:nil];
          uint64_t size = sizeNum != nil ? sizeNum.unsignedLongLongValue : [attrs fileSize];
          if (size == 0 || size > kKartPadMaxTextureFileBytes) {
            *skipped += 1;
            continue;
          }
          if (totalBytes > kKartPadMaxTextureTotalBytes - size) {
            limitExceeded = YES;
            break;
          }
          NSData *data = [NSData dataWithContentsOfFile:sourcePath options:0 error:nil];
          if (data != nil) totalBytes += data.length;
          if (KartPadWriteTextureEntry(destination, normalized, data)) {
            totalImported += 1;
            if (!isMip) *added += 1;
          } else {
            *skipped += 1;
          }
        }
      }
      if (limitExceeded) {
        if (totalImported > 0) {
          KartPadWriteTextureSummaryCache(destination, KartPadScanTextureReplacementCount(destination));
        }
        return KartPadRetroRewindFail(error, 42,
            @"That texture pack exceeds KartPad's file-count or size limit.");
      }
      if (totalImported == 0) {
        return KartPadRetroRewindFail(error, 42,
            @"That folder has no Dolphin/WiiCompiled texture replacements (.png or .dds files named tex1_...).");
      }
      KartPadWriteTextureSummaryCache(destination, KartPadScanTextureReplacementCount(destination));
      return YES;
    }

    NSString *ext = url.pathExtension.lowercaseString;
    if ([ext isEqualToString:@"png"] || [ext isEqualToString:@"dds"]) {
      if (KartPadURLIsSymlink(url) || KartPadStringHasNul(url.lastPathComponent)) {
        return KartPadRetroRewindFail(error, 42, @"That file is not a valid PNG or DDS texture.");
      }
      BOOL isMip = NO;
      if (![self isValidTextureReplacementFilename:url.lastPathComponent isSidecarMip:&isMip]) {
        return KartPadRetroRewindFail(error, 42,
            @"Texture files must use the Dolphin/WiiCompiled tex1_<W>x<H>_<hash>_<format>.png/.dds name.");
      }
      NSNumber *size = nil;
      [url getResourceValue:&size forKey:NSURLFileSizeKey error:nil];
      NSData *data = (size != nil && size.unsignedLongLongValue > 0 &&
                      size.unsignedLongLongValue <= kKartPadMaxTextureFileBytes)
          ? [NSData dataWithContentsOfURL:url options:0 error:nil] : nil;
      if (!KartPadWriteTextureEntry(destination, @[url.lastPathComponent], data)) {
        return KartPadRetroRewindFail(error, 42, @"That file is not a valid PNG or DDS texture.");
      }
      if (!isMip) *added = 1;
      KartPadWriteTextureSummaryCache(destination, KartPadScanTextureReplacementCount(destination));
      return YES;
    }

    if (![ext isEqualToString:@"zip"]) {
      return KartPadRetroRewindFail(error, 42, @"Choose a folder, a .zip texture pack, or .png/.dds texture files.");
    }

    if (KartPadURLIsSymlink(url)) {
    return KartPadRetroRewindFail(error, 38, @"Symbolic links are not supported.");
  }

  void *reader = mz_zip_reader_create();
    if (reader == nullptr || mz_zip_reader_open_file(reader, url.fileSystemRepresentation) != MZ_OK) {
      if (reader != nullptr) mz_zip_reader_delete(&reader);
      return KartPadRetroRewindFail(error, 43, @"That ZIP could not be opened.");
    }
    NSUInteger entryCount = 0;
    NSUInteger totalImported = 0;
    uint64_t totalBytes = 0;
    BOOL limitExceeded = NO;
    for (int32_t status = mz_zip_reader_goto_first_entry(reader);
         status == MZ_OK;
         status = mz_zip_reader_goto_next_entry(reader)) {
      @autoreleasepool {
        entryCount += 1;
        if (entryCount > kKartPadMaxTextureFilesPerImport) {
          limitExceeded = YES;
          break;
        }
        mz_zip_file *info = nullptr;
        if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK || info == nullptr ||
            info->filename == nullptr) {
          *skipped += 1;
          continue;
        }
        if (mz_zip_attrib_is_symlink(info->external_fa, info->version_madeby) == MZ_OK) {
          *skipped += 1;
          continue;
        }
        if (mz_zip_reader_entry_is_dir(reader) == MZ_OK) continue;
        if (KartPadBytesHaveNul(info->filename, info->filename_size)) {
          *skipped += 1;
          continue;
        }
        NSString *raw = [[NSString alloc] initWithBytes:info->filename length:info->filename_size
                                               encoding:NSUTF8StringEncoding];
        if (raw == nil || KartPadStringHasNul(raw)) { *skipped += 1; continue; }
        NSString *slashPath = [raw stringByReplacingOccurrencesOfString:@"\\" withString:@"/"];
        NSArray<NSString *> *rawParts = [slashPath componentsSeparatedByString:@"/"];
        NSMutableArray<NSString *> *nonEmpty = [NSMutableArray array];
        for (NSString *part in rawParts) {
          if (part.length > 0) [nonEmpty addObject:part];
        }
        if (nonEmpty.count > kKartPadMaxArchiveDepth) { *skipped += 1; continue; }
        NSArray<NSString *> *normalized = KartPadNormalizedTextureRelativeParts(nonEmpty);
        if (normalized == nil) { *skipped += 1; continue; }
        BOOL isMip = NO;
        if (![self isValidTextureReplacementFilename:normalized.lastObject isSidecarMip:&isMip]) {
          *skipped += 1;
          continue;
        }
        if ((info->flag & MZ_ZIP_FLAG_ENCRYPTED) != 0 ||
            info->uncompressed_size < 4 ||
            (uint64_t)info->uncompressed_size > kKartPadMaxTextureFileBytes) {
          *skipped += 1;
          continue;
        }
        const uint64_t entryBytes = (uint64_t)info->uncompressed_size;
        if (totalBytes > kKartPadMaxTextureTotalBytes - entryBytes) {
          limitExceeded = YES;
          break;
        }
        uint64_t readBytes = 0;
        BOOL entryLimitExceeded = NO;
        NSData *data = KartPadReadBoundedZipEntry(
            reader, info->uncompressed_size,
            std::min(kKartPadMaxTextureFileBytes, kKartPadMaxTextureTotalBytes - totalBytes),
            &readBytes, &entryLimitExceeded);
        totalBytes += readBytes;
        if (entryLimitExceeded || totalBytes > kKartPadMaxTextureTotalBytes) {
          limitExceeded = YES;
          break;
        }
        if (KartPadWriteTextureEntry(destination, normalized, data)) {
          totalImported += 1;
          if (!isMip) *added += 1;
        } else {
          *skipped += 1;
        }
      }
    }
    mz_zip_reader_close(reader);
    mz_zip_reader_delete(&reader);
    if (limitExceeded) {
      if (totalImported > 0) {
        KartPadWriteTextureSummaryCache(destination, KartPadScanTextureReplacementCount(destination));
      }
      return KartPadRetroRewindFail(error, 43,
          @"That texture pack exceeds KartPad's file-count or size limit.");
    }
    if (totalImported == 0) {
      return KartPadRetroRewindFail(error, 42,
          @"That ZIP has no valid Dolphin/WiiCompiled texture replacements (.png or .dds files named tex1_...).");
    }
    KartPadWriteTextureSummaryCache(destination, KartPadScanTextureReplacementCount(destination));
    return YES;
  } @finally {
    if (accessed) [url stopAccessingSecurityScopedResource];
  }
}

+ (NSUInteger)removeAllTextureReplacements {
  NSUInteger removed = self.textureReplacementCount;
  NSFileManager *files = NSFileManager.defaultManager;
  [files removeItemAtPath:self.textureReplacementsPath error:nil];
  [files removeItemAtPath:KartPadTextureSummaryCachePath() error:nil];
  [self setTextureReplacementsEnabled:NO error:nil];
  return removed;
}

#pragma mark - Full Profile Transfer (#234, #203)

static constexpr NSInteger kKartPadProfileSchemaVersion = 1;
static constexpr NSUInteger kKartPadProfileSettingBytes = 256;
static constexpr NSUInteger kKartPadProfileMiiBytes = 779968;
static constexpr NSUInteger kKartPadProfileSaveBytes = 0x2bc000;
static constexpr NSUInteger kKartPadProfileRatingV2BaseBytes = 8 + 100 * 12;
static constexpr NSUInteger kKartPadProfileRatingV2PendingBytes = kKartPadProfileRatingV2BaseBytes + 8;
static constexpr NSUInteger kKartPadProfileRatingV1BaseBytes = 8 + 100 * 16;
static constexpr NSUInteger kKartPadProfileRatingV1TailBytes = kKartPadProfileRatingV1BaseBytes + 32;
static constexpr NSUInteger kKartPadProfileFriendBytes = 4 * 0x3a20;
static constexpr uint32_t kKartPadProfileRatingMaxV2 = 1000000u;
static constexpr NSUInteger kKartPadProfileMaxEntries = 14;
static constexpr uint64_t kKartPadProfileMaxUncompressed = 16ULL * 1024ULL * 1024ULL;
static constexpr NSUInteger kKartPadProfileMaxManifestBytes = 16 * 1024;
static NSString *const kKartPadLegacyRatingPath = @"NAND/shared2/Pulsar/RetroRewind6/RRRating.pul";

static NSArray<NSString *> *KartPadProfileComponentOrder() {
  return @[
    @"setting",
    @"mii",
    @"original",
    @"retro_rewind",
    @"retro_rewind_separate",
    @"retro_rating",
    @"retro_friend",
  ];
}

static NSDictionary<NSString *, NSString *> *KartPadProfileComponentPaths() {
  return @{
    @"setting" : @"NAND/title/00000001/00000002/data/setting.txt",
    @"mii" : @"NAND/shared2/menu/FaceLib/RFL_DB.dat",
    @"original" : @"NAND/title/00010004/524d4350/data/rksys.dat",
    @"retro_rewind" : @"RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat",
    @"retro_rewind_separate" : @"RetroRewind/riivolution/save/RetroWFC2/RMCP/rksys.dat",
    @"retro_rating" : @"NAND/shared2/Pulsar/RRRating/RRRating.pul",
    @"retro_friend" : @"NAND/shared2/Pulsar/RRFriend/RRFriend.pul",
  };
}

static NSString *KartPadProfilePendingDir() {
  return [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:@"PendingProfileTransfer"];
}

static NSString *KartPadProfilePendingManifestPath() {
  return [KartPadProfilePendingDir() stringByAppendingPathComponent:@"manifest.json"];
}

static NSString *KartPadSha256Hex(NSData *data) {
  unsigned char digest[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes, (CC_LONG)data.length, digest);
  NSMutableString *hex = [NSMutableString stringWithCapacity:CC_SHA256_DIGEST_LENGTH * 2];
  for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; ++i) {
    [hex appendFormat:@"%02x", digest[i]];
  }
  return hex;
}

static uint32_t KartPadCrc32(const uint8_t *bytes, size_t len) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < len; ++i) {
    crc ^= bytes[i];
    for (int bit = 0; bit < 8; ++bit) {
      crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
    }
  }
  return ~crc;
}

static uint32_t KartPadReadBE32(const uint8_t *p) {
  return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static uint16_t KartPadReadBE16(const uint8_t *p) {
  return (uint16_t)(((uint16_t)p[0] << 8) | (uint16_t)p[1]);
}

static BOOL KartPadValidateSettingTxt(NSData *data, NSError **error) {
  if (data.length != kKartPadProfileSettingBytes) {
    return KartPadRetroRewindFail(error, 51, @"Console identity setting.txt must be exactly 256 bytes.");
  }
  const uint8_t *bytes = static_cast<const uint8_t *>(data.bytes);
  uint32_t key = 0x73b5dbfau;
  NSMutableString *decoded = [NSMutableString stringWithCapacity:kKartPadProfileSettingBytes];
  for (NSUInteger i = 0; i < kKartPadProfileSettingBytes; ++i) {
    if (bytes[i] == 0) break;
    uint8_t ch = (uint8_t)(bytes[i] ^ (key & 0xffu));
    [decoded appendFormat:@"%c", ch];
    key = (key << 1) | (key >> 31);
  }
  NSMutableDictionary<NSString *, NSString *> *fields = [NSMutableDictionary dictionary];
  NSCharacterSet *lineBreaks = [NSCharacterSet characterSetWithCharactersInString:@"\r\n"];
  for (NSString *rawLine in [decoded componentsSeparatedByCharactersInSet:lineBreaks]) {
    NSString *line = [rawLine stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    NSRange eq = [line rangeOfString:@"="];
    if (eq.location != NSNotFound && eq.location > 0) {
      NSString *k = [[line substringToIndex:eq.location]
          stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
      NSString *v = [[line substringFromIndex:eq.location + 1]
          stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
      fields[k] = v;
    }
  }
  NSString *serial = fields[@"SERNO"] ?: @"";
  NSRegularExpression *serialRe = [NSRegularExpression regularExpressionWithPattern:@"^[0-9]{9}$"
                                                                            options:0 error:nil];
  if ([serialRe numberOfMatchesInString:serial options:0 range:NSMakeRange(0, serial.length)] != 1 ||
      [serial isEqualToString:@"000000000"]) {
    return KartPadRetroRewindFail(error, 51, @"Console identity setting.txt has an invalid serial number.");
  }
  if (fields[@"CODE"].length == 0 || fields[@"AREA"].length == 0 || fields[@"GAME"].length == 0) {
    return KartPadRetroRewindFail(error, 51, @"Console identity setting.txt is missing required region fields.");
  }
  return YES;
}

static BOOL KartPadValidateMiiDatabase(NSData *data, NSError **error) {
  if (data.length != kKartPadProfileMiiBytes) {
    return KartPadRetroRewindFail(error, 52, @"The Mii database in this profile backup has an invalid size.");
  }
  const uint8_t *b = static_cast<const uint8_t *>(data.bytes);
  if (b[0] != 'R' || b[1] != 'N' || b[2] != 'O' || b[3] != 'D') {
    return KartPadRetroRewindFail(error, 52, @"The Mii database in this profile backup has an invalid header.");
  }
  uint16_t crc = 0;
  for (NSUInteger i = 0; i < 0x1F1DE; ++i) {
    crc ^= (uint16_t)((uint16_t)b[i] << 8);
    for (int bit = 0; bit < 8; ++bit) {
      crc = (crc & 0x8000u) ? (uint16_t)((crc << 1) ^ 0x1021u) : (uint16_t)(crc << 1);
    }
  }
  uint16_t stored = KartPadReadBE16(b + 0x1F1DE);
  if (crc != stored) {
    return KartPadRetroRewindFail(error, 52, @"The Mii database in this profile backup failed its checksum.");
  }
  return YES;
}

static BOOL KartPadValidateSaveFile(NSData *data, NSError **error) {
  if (data.length != kKartPadProfileSaveBytes) {
    return KartPadRetroRewindFail(error, 53, @"A Mario Kart Wii save must be exactly 2,867,200 bytes.");
  }
  const uint8_t *b = static_cast<const uint8_t *>(data.bytes);
  if (memcmp(b, "RKSD0006", 8) != 0) {
    return KartPadRetroRewindFail(error, 53, @"The save file in this profile backup is not a Mario Kart Wii RKSYS save.");
  }
  uint32_t stored = KartPadReadBE32(b + 0x27ffc);
  uint32_t computed = KartPadCrc32(b, 0x27ffc);
  if (stored != computed) {
    return KartPadRetroRewindFail(error, 53, @"A save file in this profile backup failed its checksum.");
  }
  return YES;
}

static void KartPadWriteBE32(uint8_t *p, uint32_t v) {
  p[0] = static_cast<uint8_t>((v >> 24) & 0xffu);
  p[1] = static_cast<uint8_t>((v >> 16) & 0xffu);
  p[2] = static_cast<uint8_t>((v >> 8) & 0xffu);
  p[3] = static_cast<uint8_t>(v & 0xffu);
}

static void KartPadWriteBE16(uint8_t *p, uint16_t v) {
  p[0] = static_cast<uint8_t>((v >> 8) & 0xffu);
  p[1] = static_cast<uint8_t>(v & 0xffu);
}

static NSData * _Nullable KartPadNormalizeRatingToV2(NSData *data, NSError **error) {
  if (data.length < 8) {
    KartPadRetroRewindFail(error, 54, @"Unsupported rating file length.");
    return nil;
  }
  const uint8_t *b = static_cast<const uint8_t *>(data.bytes);
  if (KartPadReadBE32(b) != 0x52525254u || KartPadReadBE16(b + 6) != 100) {
    KartPadRetroRewindFail(error, 54, @"Unsupported rating file format.");
    return nil;
  }
  const uint16_t version = KartPadReadBE16(b + 4);
  if (version == 2) {
    if (data.length != kKartPadProfileRatingV2BaseBytes &&
        data.length != kKartPadProfileRatingV2PendingBytes) {
      KartPadRetroRewindFail(error, 54, @"Unsupported rating file length.");
      return nil;
    }
    NSMutableSet<NSNumber *> *seen = [NSMutableSet set];
    for (NSUInteger i = 0; i < 100; ++i) {
      const uint8_t *entry = b + 8 + i * 12;
      const uint32_t pid = KartPadReadBE32(entry);
      const uint32_t vr = KartPadReadBE32(entry + 4);
      const uint32_t br = KartPadReadBE32(entry + 8);
      if (pid == 0) {
        if (vr != 0 || br != 0) {
          KartPadRetroRewindFail(error, 54, @"Invalid empty rating slot.");
          return nil;
        }
      } else {
        if (pid < 1 || pid >= 1000000000u || [seen containsObject:@(pid)]) {
          KartPadRetroRewindFail(error, 54, @"Invalid or duplicate rating profile.");
          return nil;
        }
        [seen addObject:@(pid)];
        if (vr > kKartPadProfileRatingMaxV2 || br > kKartPadProfileRatingMaxV2) {
          KartPadRetroRewindFail(error, 54, @"Invalid rating value.");
          return nil;
        }
      }
    }
    if (data.length == kKartPadProfileRatingV2PendingBytes) {
      const uint32_t pendingPid = KartPadReadBE32(b + kKartPadProfileRatingV2BaseBytes);
      const uint32_t pendingVr = KartPadReadBE32(b + kKartPadProfileRatingV2BaseBytes + 4);
      if (!(pendingPid == 0 && pendingVr == 0)) {
        if (pendingPid < 1 || pendingPid >= 1000000000u ||
            pendingVr > kKartPadProfileRatingMaxV2) {
          KartPadRetroRewindFail(error, 54, @"Invalid pending race rating entry.");
          return nil;
        }
      }
    }
    return [data copy];
  }
  if (version == 1) {
    if (data.length != kKartPadProfileRatingV1BaseBytes &&
        data.length != kKartPadProfileRatingV1TailBytes) {
      KartPadRetroRewindFail(error, 54, @"Unsupported rating file length.");
      return nil;
    }
    NSMutableData *out = [NSMutableData dataWithLength:kKartPadProfileRatingV2BaseBytes];
    uint8_t *dst = static_cast<uint8_t *>(out.mutableBytes);
    KartPadWriteBE32(dst, 0x52525254u);
    KartPadWriteBE16(dst + 4, 2);
    KartPadWriteBE16(dst + 6, 100);
    NSMutableSet<NSNumber *> *seen = [NSMutableSet set];
    NSUInteger outSlot = 0;
    for (NSUInteger i = 0; i < 100; ++i) {
      const uint8_t *entry = b + 8 + i * 16;
      const uint32_t flags = KartPadReadBE32(entry + 12);
      if (flags != 0 && flags != 1) {
        KartPadRetroRewindFail(error, 54, @"Unsupported rating entry flags.");
        return nil;
      }
      if (flags == 1) {
        const uint32_t pid = KartPadReadBE32(entry);
        if (pid < 1 || pid >= 1000000000u || [seen containsObject:@(pid)]) {
          KartPadRetroRewindFail(error, 54, @"Invalid or duplicate rating profile.");
          return nil;
        }
        [seen addObject:@(pid)];
        const uint32_t vrBits = KartPadReadBE32(entry + 4);
        const uint32_t brBits = KartPadReadBE32(entry + 8);
        float vrF = 0.0f, brF = 0.0f;
        memcpy(&vrF, &vrBits, sizeof(float));
        memcpy(&brF, &brBits, sizeof(float));
        if (!isfinite(vrF) || vrF < 0.0f || vrF > 10000.0f ||
            !isfinite(brF) || brF < 0.0f || brF > 10000.0f) {
          KartPadRetroRewindFail(error, 54, @"Invalid rating value.");
          return nil;
        }
        const uint32_t vr = std::min<uint32_t>(kKartPadProfileRatingMaxV2, static_cast<uint32_t>(static_cast<double>(vrF) * 100.0 + 0.5));
        const uint32_t br = std::min<uint32_t>(kKartPadProfileRatingMaxV2, static_cast<uint32_t>(static_cast<double>(brF) * 100.0 + 0.5));
        uint8_t *outEntry = dst + 8 + outSlot * 12;
        KartPadWriteBE32(outEntry, pid);
        KartPadWriteBE32(outEntry + 4, vr);
        KartPadWriteBE32(outEntry + 8, br);
        outSlot += 1;
      }
    }
    return out;
  }
  KartPadRetroRewindFail(error, 54, @"Unsupported rating file format.");
  return nil;
}

static BOOL KartPadValidateRatingFile(NSData *data, NSError **error) {
  return KartPadNormalizeRatingToV2(data, error) != nil;
}

static BOOL KartPadValidateFriendListFile(NSData *data, NSError **error) {
  if (data.length != kKartPadProfileFriendBytes) {
    return KartPadRetroRewindFail(error, 54, @"A Retro Rewind friend list (RRFriend.pul) must be exactly 59,520 bytes.");
  }
  return YES;
}

static BOOL KartPadValidateProfileComponent(NSString *key, NSData *data, NSError **error) {
  if ([key isEqualToString:@"setting"]) return KartPadValidateSettingTxt(data, error);
  if ([key isEqualToString:@"mii"]) return KartPadValidateMiiDatabase(data, error);
  if ([key isEqualToString:@"original"] ||
      [key isEqualToString:@"retro_rewind"] ||
      [key isEqualToString:@"retro_rewind_separate"]) {
    return KartPadValidateSaveFile(data, error);
  }
  if ([key isEqualToString:@"retro_rating"]) return KartPadValidateRatingFile(data, error);
  if ([key isEqualToString:@"retro_friend"]) return KartPadValidateFriendListFile(data, error);
  return KartPadRetroRewindFail(error, 55, @"Unsupported profile component.");
}

static NSString * _Nullable KartPadNormalizedCountryCode(NSString * _Nullable raw) {
  if (raw == nil) return nil;
  NSString *upper = [[raw stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] uppercaseString];
  if (upper.length != 2) return nil;
  unichar c0 = [upper characterAtIndex:0];
  unichar c1 = [upper characterAtIndex:1];
  if (c0 < 'A' || c0 > 'Z' || c1 < 'A' || c1 > 'Z') return nil;
  return upper;
}

+ (BOOL)hasPendingProfileTransfer {
  return [NSFileManager.defaultManager fileExistsAtPath:KartPadProfilePendingManifestPath()];
}

+ (BOOL)cancelPendingProfileTransfer:(NSError **)error {
  NSString *dir = KartPadProfilePendingDir();
  if (![NSFileManager.defaultManager fileExistsAtPath:dir]) return YES;
  return [NSFileManager.defaultManager removeItemAtPath:dir error:error];
}

+ (nullable NSDictionary *)exportFullProfileToURL:(NSURL *)url
                                      countryCode:(nullable NSString *)countryCode
                                            error:(NSError **)error {
  NSString *support = KartPadRetroRewindSupportRoot();
  NSDictionary<NSString *, NSString *> *paths = KartPadProfileComponentPaths();
  NSMutableDictionary<NSString *, NSData *> *collected = [NSMutableDictionary dictionary];
  NSMutableArray<NSString *> *order = [NSMutableArray array];
  uint64_t totalBytes = 0;

  for (NSString *key in KartPadProfileComponentOrder()) {
    NSString *fullPath = [support stringByAppendingPathComponent:paths[key]];
    if (![NSFileManager.defaultManager fileExistsAtPath:fullPath]) {
      if ([key isEqualToString:@"retro_rating"]) {
        NSString *legacyPath = [support stringByAppendingPathComponent:kKartPadLegacyRatingPath];
        if (![NSFileManager.defaultManager fileExistsAtPath:legacyPath]) continue;
        fullPath = legacyPath;
      } else {
        continue;
      }
    }
    NSData *data = [NSData dataWithContentsOfFile:fullPath options:0 error:error];
    if (data == nil) return nil;
    if ([key isEqualToString:@"retro_rating"]) {
      data = KartPadNormalizeRatingToV2(data, error);
      if (data == nil) return nil;
    } else if (!KartPadValidateProfileComponent(key, data, error)) {
      return nil;
    }
    collected[key] = data;
    [order addObject:key];
    totalBytes += data.length;
  }
  if (order.count == 0) {
    KartPadRetroRewindFail(error, 50,
        @"No KartPad profile data exists yet. Start the game once to create a profile before exporting.");
    return nil;
  }

  NSMutableDictionary *filesManifest = [NSMutableDictionary dictionary];
  for (NSString *key in order) {
    NSData *data = collected[key];
    filesManifest[key] = @{
      @"path" : paths[key],
      @"size" : @(data.length),
      @"sha256" : KartPadSha256Hex(data),
    };
  }
  NSMutableDictionary *manifest = [@{
    @"schema" : @(kKartPadProfileSchemaVersion),
    @"platform" : @"ios",
    @"files" : filesManifest,
  } mutableCopy];
  NSString *country = KartPadNormalizedCountryCode(countryCode);
  if (country != nil) manifest[@"country"] = country;

  NSData *manifestData = [NSJSONSerialization dataWithJSONObject:manifest
                                                         options:NSJSONWritingPrettyPrinted
                                                           error:error];
  if (manifestData == nil) return nil;

  BOOL accessed = [url startAccessingSecurityScopedResource];
  void *writer = nullptr;
  @try {
    writer = mz_zip_writer_create();
    if (writer == nullptr ||
        mz_zip_writer_open_file(writer, url.fileSystemRepresentation, 0, 0) != MZ_OK) {
      KartPadRetroRewindFail(error, 56, @"Could not create the profile backup archive.");
      return nil;
    }
    mz_zip_writer_set_compress_method(writer, MZ_COMPRESS_METHOD_DEFLATE);

    BOOL (^writeEntry)(NSString *, NSData *) = ^BOOL(NSString *entryName, NSData *payload) {
      mz_zip_file info = {};
      info.filename = entryName.UTF8String;
      info.filename_size = (uint16_t)strlen(info.filename);
      info.compression_method = MZ_COMPRESS_METHOD_DEFLATE;
      info.uncompressed_size = (int64_t)payload.length;
      return mz_zip_writer_add_buffer(writer, const_cast<void *>(payload.bytes),
                                      (int32_t)payload.length, &info) == MZ_OK;
    };

    if (!writeEntry(@"manifest.json", manifestData)) {
      KartPadRetroRewindFail(error, 56, @"Failed writing profile manifest.");
      return nil;
    }
    for (NSString *key in order) {
      if (!writeEntry(paths[key], collected[key])) {
        KartPadRetroRewindFail(error, 56, @"Failed writing profile component.");
        return nil;
      }
    }
    if (mz_zip_writer_close(writer) != MZ_OK) {
      KartPadRetroRewindFail(error, 56, @"Failed finalizing profile backup archive.");
      return nil;
    }
    mz_zip_writer_delete(&writer);
    writer = nullptr;
  } @finally {
    if (writer != nullptr) {
      mz_zip_writer_close(writer);
      mz_zip_writer_delete(&writer);
    }
    if (accessed) [url stopAccessingSecurityScopedResource];
  }

  NSMutableDictionary *summary = [@{
    @"components" : order,
    @"totalBytes" : @(totalBytes),
  } mutableCopy];
  if (country != nil) summary[@"country"] = country;
  return summary;
}

+ (nullable NSDictionary *)stageFullProfileImportFromURL:(NSURL *)url
                                   hasConflictingPending:(BOOL)hasConflicting
                                                   error:(NSError **)error {
  if (hasConflicting || self.hasPendingProfileTransfer) {
    KartPadRetroRewindFail(error, 57,
        @"Restart KartPad to apply or cancel pending data changes before importing a profile.");
    return nil;
  }

  BOOL accessed = [url startAccessingSecurityScopedResource];
  NSMutableDictionary<NSString *, NSData *> *entries = [NSMutableDictionary dictionary];
  @try {
    if (KartPadURLIsSymlink(url)) {
      KartPadRetroRewindFail(error, 58, @"Symbolic links are not supported.");
      return nil;
    }

    void *reader = mz_zip_reader_create();
    if (reader == nullptr || mz_zip_reader_open_file(reader, url.fileSystemRepresentation) != MZ_OK) {
      if (reader != nullptr) mz_zip_reader_delete(&reader);
      KartPadRetroRewindFail(error, 58, @"That profile backup ZIP could not be opened.");
      return nil;
    }
    uint64_t totalBytes = 0;
    NSUInteger fileCount = 0;
    NSUInteger totalEntries = 0;
    static constexpr NSUInteger kKartPadProfileMaxTotalEntries = 64;
    BOOL readFailed = NO;
    NSString *failMessage = nil;
    for (int32_t status = mz_zip_reader_goto_first_entry(reader);
         status == MZ_OK;
         status = mz_zip_reader_goto_next_entry(reader)) {
      @autoreleasepool {
        totalEntries += 1;
        if (totalEntries > kKartPadProfileMaxTotalEntries) {
          readFailed = YES; failMessage = @"Profile backup contains too many files."; break;
        }
        mz_zip_file *info = nullptr;
        if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK || info == nullptr ||
            info->filename == nullptr) {
          readFailed = YES; failMessage = @"Unreadable entry inside profile backup."; break;
        }
        if (mz_zip_attrib_is_symlink(info->external_fa, info->version_madeby) == MZ_OK) {
          readFailed = YES; failMessage = @"Profile backup contains an unsupported symlink."; break;
        }
        if (mz_zip_reader_entry_is_dir(reader) == MZ_OK) continue;
        fileCount += 1;
        if (fileCount > kKartPadProfileMaxEntries) {
          readFailed = YES; failMessage = @"Profile backup contains too many files."; break;
        }
        if ((info->flag & MZ_ZIP_FLAG_ENCRYPTED) != 0) {
          readFailed = YES; failMessage = @"Encrypted profile backups are not supported."; break;
        }
        if (KartPadBytesHaveNul(info->filename, info->filename_size)) {
          readFailed = YES; failMessage = @"Profile backup contains an unsafe path."; break;
        }
        NSString *raw = [[NSString alloc] initWithBytes:info->filename length:info->filename_size
                                               encoding:NSUTF8StringEncoding];
        if (raw == nil || KartPadStringHasNul(raw)) {
          readFailed = YES; failMessage = @"Profile backup contains an unsafe path."; break;
        }
        NSString *name = [raw stringByReplacingOccurrencesOfString:@"\\" withString:@"/"];
        if (name.length == 0 || [name hasPrefix:@"/"]) {
          readFailed = YES; failMessage = @"Profile backup contains an unsafe path."; break;
        }
        NSArray<NSString *> *parts = [name componentsSeparatedByString:@"/"];
        if (parts.count > kKartPadMaxArchiveDepth) {
          readFailed = YES; failMessage = @"Profile backup contains an unsafe path."; break;
        }
        for (NSString *part in parts) {
          if (part.length == 0 || [part isEqualToString:@".."] || [part isEqualToString:@"."]) {
            readFailed = YES; failMessage = @"Profile backup contains an unsafe path."; break;
          }
        }
        if (readFailed) break;
        if (entries[name] != nil) {
          readFailed = YES; failMessage = @"Profile backup contains duplicate files."; break;
        }
        if (info->uncompressed_size < 0) {
          readFailed = YES; failMessage = @"Profile backup exceeds the maximum allowed size."; break;
        }
        uint64_t size = (uint64_t)info->uncompressed_size;
        if (size > kKartPadProfileMaxUncompressed || totalBytes > kKartPadProfileMaxUncompressed - size) {
          readFailed = YES; failMessage = @"Profile backup exceeds the maximum allowed size."; break;
        }
        NSData *buf = KartPadReadBoundedZipEntry(
            reader, info->uncompressed_size, kKartPadProfileMaxUncompressed - totalBytes);
        if (buf == nil) {
          readFailed = YES; failMessage = @"Could not read an entry from the profile backup."; break;
        }
        totalBytes += buf.length;
        entries[name] = buf;
      }
    }
    mz_zip_reader_close(reader);
    mz_zip_reader_delete(&reader);
    if (readFailed) {
      KartPadRetroRewindFail(error, 58, failMessage ?: @"Invalid profile backup archive.");
      return nil;
    }
  } @finally {
    if (accessed) [url stopAccessingSecurityScopedResource];
  }

  NSData *manifestBytes = entries[@"manifest.json"];
  if (manifestBytes == nil || manifestBytes.length == 0 || manifestBytes.length > kKartPadProfileMaxManifestBytes) {
    KartPadRetroRewindFail(error, 59, @"This file is not a valid KartPad profile backup (missing manifest.json).");
    return nil;
  }
  id parsed = [NSJSONSerialization JSONObjectWithData:manifestBytes options:0 error:error];
  if (![parsed isKindOfClass:NSDictionary.class]) {
    KartPadRetroRewindFail(error, 59, @"Profile backup manifest is unreadable.");
    return nil;
  }
  NSDictionary *manifest = (NSDictionary *)parsed;
  if (![manifest[@"schema"] isKindOfClass:NSNumber.class] ||
      [manifest[@"schema"] integerValue] != kKartPadProfileSchemaVersion) {
    KartPadRetroRewindFail(error, 59, @"Unsupported KartPad profile backup version.");
    return nil;
  }
  NSDictionary *filesObj = [manifest[@"files"] isKindOfClass:NSDictionary.class] ? manifest[@"files"] : nil;
  if (filesObj.count == 0) {
    KartPadRetroRewindFail(error, 59, @"Profile backup manifest has no supported files.");
    return nil;
  }

  NSDictionary<NSString *, NSString *> *paths = KartPadProfileComponentPaths();
  NSMutableDictionary<NSString *, NSData *> *staged = [NSMutableDictionary dictionary];
  NSMutableSet<NSString *> *allowedNames = [NSMutableSet setWithObject:@"manifest.json"];
  NSMutableArray<NSString *> *components = [NSMutableArray array];

  for (NSString *key in filesObj) {
    NSString *expectedPath = paths[key];
    if (expectedPath == nil) {
      KartPadRetroRewindFail(error, 59, @"Profile backup contains an unsupported component.");
      return nil;
    }
    NSDictionary *meta = [filesObj[key] isKindOfClass:NSDictionary.class] ? filesObj[key] : nil;
    NSString *manifestPath = [meta[@"path"] isKindOfClass:NSString.class] ? meta[@"path"] : @"";
    BOOL validPath = [manifestPath isEqualToString:expectedPath] ||
        ([key isEqualToString:@"retro_rating"] && [manifestPath isEqualToString:kKartPadLegacyRatingPath]);
    if (meta == nil || !validPath) {
      KartPadRetroRewindFail(error, 59, @"Profile backup path mismatch.");
      return nil;
    }
    NSData *payload = entries[manifestPath];
    if (payload == nil || ![meta[@"size"] isKindOfClass:NSNumber.class] ||
        [meta[@"size"] unsignedIntegerValue] != payload.length) {
      KartPadRetroRewindFail(error, 59, @"Profile backup file size mismatch.");
      return nil;
    }
    NSString *expectedSha = [meta[@"sha256"] isKindOfClass:NSString.class]
        ? [meta[@"sha256"] lowercaseString] : @"";
    if (![KartPadSha256Hex(payload) isEqualToString:expectedSha]) {
      KartPadRetroRewindFail(error, 59, @"Profile backup checksum mismatch.");
      return nil;
    }
    if (!KartPadValidateProfileComponent(key, payload, error)) return nil;
    staged[key] = payload;
    [allowedNames addObject:manifestPath];
    [components addObject:key];
  }
  for (NSString *entryName in entries) {
    if (![allowedNames containsObject:entryName]) {
      KartPadRetroRewindFail(error, 59, @"Profile backup contains an unexpected file.");
      return nil;
    }
  }

  NSString *support = KartPadRetroRewindSupportRoot();
  NSString *tmpDir = [support stringByAppendingPathComponent:
      [NSString stringWithFormat:@"PendingProfileTransfer.tmp-%@", NSUUID.UUID.UUIDString]];
  NSFileManager *fm = NSFileManager.defaultManager;
  if (![fm createDirectoryAtPath:tmpDir withIntermediateDirectories:YES attributes:nil error:error]) {
    return nil;
  }
  for (NSString *key in staged) {
    NSString *binPath = [tmpDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@.bin", key]];
    if (![staged[key] writeToFile:binPath options:NSDataWritingAtomic error:error]) {
      [fm removeItemAtPath:tmpDir error:nil];
      return nil;
    }
  }
  if (![manifestBytes writeToFile:[tmpDir stringByAppendingPathComponent:@"manifest.json"]
                          options:NSDataWritingAtomic error:error]) {
    [fm removeItemAtPath:tmpDir error:nil];
    return nil;
  }
  NSString *dest = KartPadProfilePendingDir();
  if ([fm fileExistsAtPath:dest]) [fm removeItemAtPath:dest error:nil];
  if (![fm moveItemAtPath:tmpDir toPath:dest error:error]) {
    [fm removeItemAtPath:tmpDir error:nil];
    return nil;
  }

  NSString *country = [manifest[@"country"] isKindOfClass:NSString.class]
      ? KartPadNormalizedCountryCode(manifest[@"country"]) : nil;
  NSMutableDictionary *summary = [@{
    @"components" : components,
    @"hasConsoleIdentity" : @(staged[@"setting"] != nil),
  } mutableCopy];
  if (country != nil) summary[@"country"] = country;
  return summary;
}

+ (BOOL)applyPendingProfileTransferRestoredCountry:(NSString * _Nullable * _Nullable)restoredCountry
                                             error:(NSError **)error {
  if (restoredCountry != nullptr) *restoredCountry = nil;
  NSString *manifestPath = KartPadProfilePendingManifestPath();
  NSFileManager *fm = NSFileManager.defaultManager;
  if (![fm fileExistsAtPath:manifestPath]) return YES;

  NSData *manifestBytes = [NSData dataWithContentsOfFile:manifestPath options:0 error:error];
  if (manifestBytes == nil || manifestBytes.length == 0 || manifestBytes.length > kKartPadProfileMaxManifestBytes) {
    return KartPadRetroRewindFail(error, 60, @"Staged profile manifest is invalid.");
  }
  id parsed = [NSJSONSerialization JSONObjectWithData:manifestBytes options:0 error:error];
  if (![parsed isKindOfClass:NSDictionary.class]) {
    return KartPadRetroRewindFail(error, 60, @"Staged profile manifest is unreadable.");
  }
  NSDictionary *manifest = (NSDictionary *)parsed;
  if (![manifest[@"schema"] isKindOfClass:NSNumber.class] ||
      [manifest[@"schema"] integerValue] != kKartPadProfileSchemaVersion) {
    return KartPadRetroRewindFail(error, 60, @"Unsupported staged profile version.");
  }
  NSDictionary *filesObj = [manifest[@"files"] isKindOfClass:NSDictionary.class] ? manifest[@"files"] : nil;
  if (filesObj.count == 0) {
    return KartPadRetroRewindFail(error, 60, @"Staged profile transfer is empty.");
  }

  NSString *pendingDir = KartPadProfilePendingDir();
  NSDictionary<NSString *, NSString *> *paths = KartPadProfileComponentPaths();
  NSMutableDictionary<NSString *, NSData *> *verified = [NSMutableDictionary dictionary];
  for (NSString *key in filesObj) {
    if (paths[key] == nil) {
      return KartPadRetroRewindFail(error, 60, @"Unsupported staged profile component.");
    }
    NSDictionary *meta = [filesObj[key] isKindOfClass:NSDictionary.class] ? filesObj[key] : nil;
    NSString *binPath = [pendingDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@.bin", key]];
    NSData *bytes = [NSData dataWithContentsOfFile:binPath options:0 error:error];
    if (bytes == nil || meta == nil ||
        ![meta[@"size"] isKindOfClass:NSNumber.class] ||
        ![meta[@"sha256"] isKindOfClass:NSString.class] ||
        [meta[@"size"] unsignedIntegerValue] != bytes.length ||
        ![KartPadSha256Hex(bytes) isEqualToString:[meta[@"sha256"] lowercaseString]]) {
      return KartPadRetroRewindFail(error, 60, @"Staged profile file failed verification.");
    }
    if (!KartPadValidateProfileComponent(key, bytes, error)) return NO;
    verified[key] = bytes;
  }

  NSString *support = KartPadRetroRewindSupportRoot();
  NSString *backupDir = [[support stringByAppendingPathComponent:@"ProfileBackups"]
      stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
  if (![fm createDirectoryAtPath:backupDir withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }
  for (NSString *key in verified) {
    NSString *target = [support stringByAppendingPathComponent:paths[key]];
    if ([fm fileExistsAtPath:target]) {
      NSData *existing = [NSData dataWithContentsOfFile:target options:0 error:error];
      if (existing == nil) return NO;
      NSString *bkPath = [backupDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@.before", key]];
      if (![existing writeToFile:bkPath options:NSDataWritingAtomic error:error]) return NO;
    }
  }

  BOOL clearsStaleFriends = (verified[@"retro_rewind"] != nil || verified[@"retro_rewind_separate"] != nil) &&
      verified[@"retro_friend"] == nil;
  NSString *liveFriendsPath = [support stringByAppendingPathComponent:paths[@"retro_friend"]];
  if (clearsStaleFriends && [fm fileExistsAtPath:liveFriendsPath]) {
    NSData *existingFriends = [NSData dataWithContentsOfFile:liveFriendsPath options:0 error:error];
    if (existingFriends == nil) return NO;
    NSString *bkPath = [backupDir stringByAppendingPathComponent:@"retro_friend.before"];
    if (![existingFriends writeToFile:bkPath options:NSDataWritingAtomic error:error]) return NO;
  }

  NSString *marker = [support stringByAppendingPathComponent:@"NAND/.mkw_recompiled_managed_nand"];
  __block BOOL managedMarkerCreated = NO;
  NSMutableArray<NSString *> *writtenKeys = [NSMutableArray array];
  __block BOOL friendsCleared = NO;
  auto rollbackWrittenTargets = ^{
    if (friendsCleared) {
      NSString *bkFriends = [backupDir stringByAppendingPathComponent:@"retro_friend.before"];
      if ([fm fileExistsAtPath:bkFriends]) {
        NSData *oldFriends = [NSData dataWithContentsOfFile:bkFriends];
        if (oldFriends != nil) {
          [oldFriends writeToFile:liveFriendsPath options:NSDataWritingAtomic error:nil];
        }
      }
    }
    for (NSString *writtenKey in [writtenKeys reverseObjectEnumerator]) {
      NSString *target = [support stringByAppendingPathComponent:paths[writtenKey]];
      NSString *bkPath = [backupDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%@.before", writtenKey]];
      if ([fm fileExistsAtPath:bkPath]) {
        NSData *oldData = [NSData dataWithContentsOfFile:bkPath];
        if (oldData != nil) {
          [oldData writeToFile:target options:NSDataWritingAtomic error:nil];
        }
      } else if ([fm fileExistsAtPath:target]) {
        [fm removeItemAtPath:target error:nil];
      }
    }
    if (managedMarkerCreated && [fm fileExistsAtPath:marker]) {
      [fm removeItemAtPath:marker error:nil];
    }
  };

  if (verified[@"setting"] != nil || verified[@"mii"] != nil || verified[@"original"] != nil) {
    if (![fm fileExistsAtPath:marker]) {
      if (![fm createDirectoryAtPath:marker.stringByDeletingLastPathComponent
          withIntermediateDirectories:YES attributes:nil error:error]) {
        return NO;
      }
      if (![@"managed\n" writeToFile:marker atomically:YES encoding:NSUTF8StringEncoding error:error]) {
        return NO;
      }
      managedMarkerCreated = YES;
    }
  }

  for (NSString *key in verified) {
    NSString *target = [support stringByAppendingPathComponent:paths[key]];
    if (![fm createDirectoryAtPath:target.stringByDeletingLastPathComponent
       withIntermediateDirectories:YES attributes:nil error:error]) {
      rollbackWrittenTargets();
      return NO;
    }
    NSData *outBytes = verified[key];
    if ([key isEqualToString:@"retro_rating"]) {
      outBytes = KartPadNormalizeRatingToV2(outBytes, error);
      if (outBytes == nil) {
        rollbackWrittenTargets();
        return NO;
      }
    }
    if (![outBytes writeToFile:target options:NSDataWritingAtomic error:error]) {
      rollbackWrittenTargets();
      return NO;
    }
    [writtenKeys addObject:key];
  }
  if (clearsStaleFriends && [fm fileExistsAtPath:liveFriendsPath]) {
    if (![fm removeItemAtPath:liveFriendsPath error:error]) {
      rollbackWrittenTargets();
      return NO;
    }
    friendsCleared = YES;
  }

  NSString *retiredPendingDir = [[pendingDir stringByDeletingLastPathComponent]
      stringByAppendingPathComponent:[NSString stringWithFormat:@"PendingProfileTransfer.applied-%@",
                                                                NSUUID.UUID.UUIDString]];
  if (![fm moveItemAtPath:pendingDir toPath:retiredPendingDir error:error]) {
    rollbackWrittenTargets();
    return NO;
  }
  [fm removeItemAtPath:retiredPendingDir error:nil];

  NSString *country = [manifest[@"country"] isKindOfClass:NSString.class]
      ? KartPadNormalizedCountryCode(manifest[@"country"]) : nil;
  if (restoredCountry != nullptr) *restoredCountry = country;
  return YES;
}

#pragma mark - Retro Rewind Mods (#617)

static constexpr NSUInteger kKartPadMaxModFiles = 10000;
static constexpr uint64_t kKartPadMaxModFileBytes = 256ULL * 1024ULL * 1024ULL;
static constexpr uint64_t kKartPadMaxModTotalBytes = 2ULL * 1024ULL * 1024ULL * 1024ULL;
static constexpr NSUInteger kKartPadMaxXmlScanBytes = 512 * 1024;

static NSString *KartPadModConfigName(NSString *name) {
  for (NSString *config in @[@"ConfigRT.pul", @"ConfigCT.pul", @"ConfigBT.pul"]) {
    if ([config caseInsensitiveCompare:name] == NSOrderedSame) return config;
  }
  return nil;
}

static uint64_t KartPadModFileLimit(NSString *name) {
  return KartPadModConfigName(name) ? kartpad::retro_rewind::MaxConfigTextBytes : kKartPadMaxModFileBytes;
}

static NSSet<NSString *> *KartPadModCodeExtensions() {
  return [NSSet setWithArray:@[@"pul", @"dol", @"rel", @"gct"]];
}

static NSSet<NSString *> *KartPadModAssetExtensions() {
  return [NSSet setWithArray:@[
    @"szs", @"arc", @"u8", @"brres", @"brlyt", @"brlan",
    @"bmg", @"kmp", @"kcl", @"breff", @"breft", @"thp",
    @"tpl", @"brfnt", @"brstm", @"brsar", @"brwsd", @"brbnk", @"brseq",
    @"silent",
  ]];
}

static BOOL KartPadIsSupportedModAssetFilename(NSString *filename) {
  NSString *lower = filename.lowercaseString;
  NSString *ext = lower.pathExtension;
  if ([KartPadModAssetExtensions() containsObject:ext]) return YES;
  NSRegularExpression *voiceRe = [NSRegularExpression
      regularExpressionWithPattern:@"^.+\\.(?:brwsd|brbnk)\\.[a-z0-9_]+$"
                           options:0
                             error:nil];
  return [voiceRe firstMatchInString:lower options:0 range:NSMakeRange(0, lower.length)] != nil;
}

static NSDictionary<NSString *, NSString *> *KartPadModDiscDirs() {
  return @{
    @"race" : @"Race",
    @"scene" : @"Scene",
    @"sound" : @"sound",
    @"thp" : @"thp",
    @"effect" : @"Effect",
    @"demo" : @"Demo",
    @"patches" : @"patches",
  };
}

static NSDictionary<NSString *, NSArray<NSString *> *> *KartPadModCharacterSubdirs() {
  return @{
    @"driver" : @[@"Scene", @"Model", @"Driver"],
    @"allkart" : @[@"Scene", @"Model", @"Kart"],
    @"map" : @[@"Race", @"Map"],
    @"portrait" : @[@"Race", @"Portrait"],
    @"sound" : @[@"sound"],
    @"miioutfitc" : @[@"Race", @"Kart"],
  };
}

static NSSet<NSString *> *KartPadModWrapperDirs() {
  return [NSSet setWithArray:@[
    @"ct-mkwii", @"mods", @"my stuff", @"mystuff", @"retrorewind6", @"files", @"data",
  ]];
}

static NSString *const kKartPadCodeModUnsupportedMessage =
    @"This mod contains executable code patches (Code.pul, Loader.pul, .dol, .rel, .gct, or Riivolution <memory> patches). "
    @"KartPad runs ahead-of-time translated code and supports asset override mods only "
    @"(characters, vehicles, HUD/menus, tracks, sounds, and music).";

static NSString *KartPadModsManifestPath() {
  return [[KartPadRetroRewindInstaller retroRewindModsRootPath] stringByAppendingPathComponent:@"mods.json"];
}

static NSString *KartPadModsPacksDir() {
  return [[KartPadRetroRewindInstaller retroRewindModsRootPath] stringByAppendingPathComponent:@"packs"];
}

static NSString *KartPadModsGeneratedXmlPath() {
  return [[[KartPadRetroRewindInstaller retroRewindModsRootPath]
      stringByAppendingPathComponent:@"riivolution"]
      stringByAppendingPathComponent:@"kartpad-mods.xml"];
}

static BOOL KartPadXmlHasMemoryPatch(NSData *data) {
  if (data.length == 0 || data.length > kKartPadMaxXmlScanBytes) return NO;
  NSString *text = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
  if (text == nil) text = [[NSString alloc] initWithData:data encoding:NSISOLatin1StringEncoding];
  if (text == nil) return NO;
  NSRegularExpression *re = [NSRegularExpression
      regularExpressionWithPattern:@"<\\s*memory(?:[\\s/>]|$)"
                           options:NSRegularExpressionCaseInsensitive
                             error:nil];
  return [re firstMatchInString:text options:0 range:NSMakeRange(0, text.length)] != nil;
}

static NSString *KartPadXmlEscape(NSString *raw) {
  NSString *s = [raw stringByReplacingOccurrencesOfString:@"&" withString:@"&amp;"];
  s = [s stringByReplacingOccurrencesOfString:@"\"" withString:@"&quot;"];
  s = [s stringByReplacingOccurrencesOfString:@"<" withString:@"&lt;"];
  s = [s stringByReplacingOccurrencesOfString:@">" withString:@"&gt;"];
  return s;
}

static BOOL KartPadWriteModsState(BOOL enabled, NSArray<NSDictionary *> *mods, NSError **error) {
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *root = [KartPadRetroRewindInstaller retroRewindModsRootPath];
  if (![fm createDirectoryAtPath:root withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }
  NSDictionary *payload = @{@"enabled" : @(enabled), @"mods" : mods};
  NSData *json = [NSJSONSerialization dataWithJSONObject:payload
                                                 options:NSJSONWritingPrettyPrinted
                                                   error:error];
  if (json == nil) return NO;
  if (![json writeToFile:KartPadModsManifestPath() options:NSDataWritingAtomic error:error]) {
    return NO;
  }

  // Generate riivolution/kartpad-mods.xml matching Android's KartPadRetroRewindMods.
  NSString *xmlPath = KartPadModsGeneratedXmlPath();
  NSMutableArray<NSDictionary *> *active = [NSMutableArray array];
  if (enabled) {
    for (NSDictionary *mod in mods) {
      BOOL modEnabled = [mod[@"enabled"] boolValue];
      BOOL hasDisc = [mod[@"hasDisc"] boolValue];
      BOOL hasByName = [mod[@"hasByName"] boolValue];
      if (modEnabled && (hasDisc || hasByName)) [active addObject:mod];
    }
  }
  if (active.count == 0) {
    [fm removeItemAtPath:xmlPath error:nil];
    return YES;
  }
  if (![fm createDirectoryAtPath:xmlPath.stringByDeletingLastPathComponent
     withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }
  NSMutableString *xml = [NSMutableString stringWithString:
      @"<wiidisc version=\"1\">\n"
      @"  <id game=\"RMC\" />\n"
      @"  <options>\n"
      @"    <section name=\"KartPad Mods\">\n"
      @"      <option name=\"Asset Overrides\" default=\"1\">\n"
      @"        <choice name=\"Enabled\"><patch id=\"kartpad_mods\" /></choice>\n"
      @"      </option>\n"
      @"    </section>\n"
      @"  </options>\n"
      @"  <patch id=\"kartpad_mods\" root=\"/\">\n"];
  // Highest priority mod listed last so later mods override earlier ones;
  // WiiCompiled's Riivolution applies folder tags in order.
  for (NSDictionary *mod in active) {
    NSString *modId = KartPadXmlEscape(mod[@"id"]);
    if ([mod[@"hasDisc"] boolValue]) {
      [xml appendFormat:@"    <folder external=\"/packs/%@/disc\" disc=\"/\" recursive=\"true\" create=\"true\" />\n", modId];
    }
    if ([mod[@"hasByName"] boolValue]) {
      [xml appendFormat:@"    <folder external=\"/packs/%@/byname\" recursive=\"true\" create=\"false\" />\n", modId];
      [xml appendFormat:@"    <folder disc=\"/patches\" external=\"/packs/%@/byname\" recursive=\"true\" create=\"true\" />\n", modId];
    }
  }
  [xml appendString:@"  </patch>\n</wiidisc>\n"];
  return [xml writeToFile:xmlPath atomically:YES encoding:NSUTF8StringEncoding error:error];
}

// Classify a normalized relative path into (bucket: @"disc" or @"byname", relParts) or nil if skipped.
static BOOL KartPadClassifyModEntry(NSArray<NSString *> *rawParts,
                                    NSString * _Nonnull *outBucket,
                                    NSArray<NSString *> * _Nonnull *outRelParts) {
  if (rawParts.count == 0 || rawParts.count > kKartPadMaxArchiveDepth) return NO;
  NSMutableArray<NSString *> *parts = [NSMutableArray array];
  for (NSString *p in rawParts) {
    if (p.length == 0 || [p isEqualToString:@"."]) continue;
    if ([p isEqualToString:@".."] || [p containsString:@"/"] || [p containsString:@"\\"] ||
        KartPadStringHasNul(p)) return NO;
    if ([p isEqualToString:@"__MACOSX"] || [p hasPrefix:@"._"] || [p isEqualToString:@".DS_Store"]) return NO;
    [parts addObject:p];
  }
  if (parts.count == 0 || parts.count > kKartPadMaxArchiveDepth) return NO;
  NSSet<NSString *> *wrappers = KartPadModWrapperDirs();
  while (parts.count > 1 && [wrappers containsObject:parts.firstObject.lowercaseString]) {
    [parts removeObjectAtIndex:0];
  }
  NSString *config = KartPadModConfigName(parts.lastObject);
  if (config) {
    *outBucket = @"disc";
    *outRelParts = @[@"Binaries", config];
    return YES;
  }
  if (!KartPadIsSupportedModAssetFilename(parts.lastObject)) return NO;

  NSDictionary<NSString *, NSString *> *discDirs = KartPadModDiscDirs();
  for (NSUInteger i = 0; i + 1 < parts.count; ++i) {
    NSString *canonicalRoot = discDirs[parts[i].lowercaseString];
    if (canonicalRoot != nil) {
      NSMutableArray<NSString *> *discParts = [NSMutableArray arrayWithObject:canonicalRoot];
      [discParts addObjectsFromArray:[parts subarrayWithRange:NSMakeRange(i + 1, parts.count - i - 1)]];
      *outBucket = @"disc";
      *outRelParts = discParts;
      return YES;
    }
  }
  NSDictionary<NSString *, NSArray<NSString *> *> *charSubdirs = KartPadModCharacterSubdirs();
  for (NSUInteger i = 0; i + 1 < parts.count; ++i) {
    if ([parts[i].lowercaseString isEqualToString:@"character"]) {
      NSArray<NSString *> *rest = [parts subarrayWithRange:NSMakeRange(i + 1, parts.count - i - 1)];
      NSArray<NSString *> *mappedPrefix = rest.count >= 2 ? charSubdirs[rest.firstObject.lowercaseString] : nil;
      if (mappedPrefix != nil) {
        NSMutableArray<NSString *> *discParts = [mappedPrefix mutableCopy];
        [discParts addObjectsFromArray:[rest subarrayWithRange:NSMakeRange(1, rest.count - 1)]];
        *outBucket = @"disc";
        *outRelParts = discParts;
        return YES;
      }
      if (rest.count == 1 && [rest.firstObject.lowercaseString hasSuffix:@".szs"]) {
        *outBucket = @"disc";
        *outRelParts = @[@"Race", @"Kart", rest.firstObject];
        return YES;
      }
    }
  }
  for (NSUInteger i = 0; i + 1 < parts.count; ++i) {
    if ([parts[i].lowercaseString isEqualToString:@"strm"]) {
      NSMutableArray<NSString *> *discParts = [NSMutableArray arrayWithObjects:@"sound", @"strm", nil];
      [discParts addObjectsFromArray:[parts subarrayWithRange:NSMakeRange(i + 1, parts.count - i - 1)]];
      *outBucket = @"disc";
      *outRelParts = discParts;
      return YES;
    }
  }
  // Preserve relative subdirectories under byname/ to prevent same-basename collisions
  // across subfolders, while Riivolution matches by filename and mounts under /patches (#617).
  *outBucket = @"byname";
  *outRelParts = parts;
  return YES;
}

static NSString *KartPadFormatOverlayRootsLine(NSArray<NSString *> *entries) {
  NSMutableArray<NSString *> *quoted = [NSMutableArray arrayWithCapacity:entries.count];
  for (NSString *entry in entries) {
    NSString *escaped = [[entry stringByReplacingOccurrencesOfString:@"\\" withString:@"\\\\"]
        stringByReplacingOccurrencesOfString:@"\"" withString:@"\\\""];
    [quoted addObject:[NSString stringWithFormat:@"\"%@\"", escaped]];
  }
  return [NSString stringWithFormat:@"overlay_roots = [%@]", [quoted componentsJoinedByString:@", "]];
}

static NSMutableArray<NSString *> *KartPadParseOverlayRootsLine(NSString *line) {
  NSMutableArray<NSString *> *entries = [NSMutableArray array];
  NSRange eq = [line rangeOfString:@"="];
  if (eq.location == NSNotFound) return entries;
  NSString *rhs = [line substringFromIndex:eq.location + 1];
  NSRegularExpression *regex = [NSRegularExpression regularExpressionWithPattern:@"\"((?:[^\"\\\\]|\\\\.)*)\""
                                                                         options:0 error:nil];
  for (NSTextCheckingResult *match in [regex matchesInString:rhs options:0 range:NSMakeRange(0, rhs.length)]) {
    if (match.numberOfRanges > 1) {
      NSString *raw = [rhs substringWithRange:[match rangeAtIndex:1]];
      NSString *unescaped = [[raw stringByReplacingOccurrencesOfString:@"\\\"" withString:@"\""]
          stringByReplacingOccurrencesOfString:@"\\\\" withString:@"\\"];
      if (unescaped.length > 0 && ![entries containsObject:unescaped]) {
        [entries addObject:unescaped];
      }
    }
  }
  return entries;
}

static BOOL KartPadRewriteOverlayRootsInConfig(BOOL includeMods, NSError **error) {
  NSString *configPath = [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:@"Config.toml"];
  NSString *config = [NSString stringWithContentsOfFile:configPath encoding:NSUTF8StringEncoding error:nil] ?: @"";

  NSString *normalizedConfig = [[config stringByReplacingOccurrencesOfString:@"\r\n" withString:@"\n"]
      stringByReplacingOccurrencesOfString:@"\r" withString:@"\n"];
  NSMutableArray<NSString *> *lines = [[normalizedConfig componentsSeparatedByString:@"\n"] mutableCopy];
  NSInteger pathsStart = -1;
  NSInteger pathsEnd = (NSInteger)lines.count;
  NSInteger existingKeyIndex = -1;
  for (NSInteger i = 0; i < (NSInteger)lines.count; ++i) {
    NSString *trimmed = [lines[(NSUInteger)i] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if ([trimmed hasPrefix:@"["] && [trimmed hasSuffix:@"]"]) {
      if (pathsStart >= 0) {
        pathsEnd = i;
        break;
      }
      if ([trimmed isEqualToString:@"[paths]"]) {
        pathsStart = i;
      }
    } else if (pathsStart >= 0 && [trimmed hasPrefix:@"overlay_roots"]) {
      NSString *rest = [[trimmed substringFromIndex:13]
          stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
      if ([rest hasPrefix:@"="]) {
        existingKeyIndex = i;
      }
    }
  }

  NSMutableArray<NSString *> *roots = existingKeyIndex >= 0
      ? KartPadParseOverlayRootsLine(lines[(NSUInteger)existingKeyIndex])
      : [NSMutableArray array];
  [roots removeObject:@"RetroRewindMods"];
  if (includeMods) {
    [roots insertObject:@"RetroRewindMods" atIndex:0];
    if (![roots containsObject:@"RetroRewind/RetroRewind6"]) {
      [roots addObject:@"RetroRewind/RetroRewind6"];
    }
  } else {
    [roots removeObject:@"RetroRewind/RetroRewind6"];
  }

  if (existingKeyIndex >= 0) {
    if (roots.count > 0) {
      lines[(NSUInteger)existingKeyIndex] = KartPadFormatOverlayRootsLine(roots);
    } else {
      [lines removeObjectAtIndex:(NSUInteger)existingKeyIndex];
    }
  } else if (includeMods) {
    NSString *overlayLine = KartPadFormatOverlayRootsLine(roots);
    if (pathsStart >= 0) {
      [lines insertObject:overlayLine atIndex:(NSUInteger)pathsEnd];
    } else {
      if (lines.count > 0 && lines.lastObject.length > 0) [lines addObject:@""];
      [lines addObject:@"[paths]"];
      [lines addObject:overlayLine];
    }
  }

  NSString *updated = [lines componentsJoinedByString:@"\n"];
  if (![updated hasSuffix:@"\n"]) updated = [updated stringByAppendingString:@"\n"];
  if ([updated isEqualToString:config]) return YES;
  [NSFileManager.defaultManager createDirectoryAtPath:KartPadRetroRewindSupportRoot()
                          withIntermediateDirectories:YES attributes:nil error:nil];
  return [updated writeToFile:configPath atomically:YES encoding:NSUTF8StringEncoding error:error];
}

+ (NSString *)retroRewindModsRootPath {
  return [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:@"RetroRewindMods"];
}

static NSRecursiveLock *KartPadModsLock(void) {
  static NSRecursiveLock *lock = nil;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    lock = [NSRecursiveLock new];
  });
  return lock;
}

static BOOL KartPadStreamFileToPath(NSString *sourcePath,
                                    NSString *destPath,
                                    uint64_t maxFileBytes,
                                    uint64_t maxRemainingBytes,
                                    uint64_t *bytesWrittenOut,
                                    BOOL *limitExceededOut,
                                    NSError **error) {
  if (bytesWrittenOut != nullptr) *bytesWrittenOut = 0;
  if (limitExceededOut != nullptr) *limitExceededOut = NO;
  NSFileHandle *reader = [NSFileHandle fileHandleForReadingAtPath:sourcePath];
  if (reader == nil) {
    return KartPadRetroRewindFail(error, 62, @"Could not read a selected mod file.");
  }
  NSFileManager *fm = NSFileManager.defaultManager;
  if (![fm createFileAtPath:destPath contents:nil attributes:nil]) {
    [reader closeFile];
    return KartPadRetroRewindFail(error, 62, @"Could not create a mod destination file.");
  }
  NSFileHandle *writer = [NSFileHandle fileHandleForWritingAtPath:destPath];
  if (writer == nil) {
    [reader closeFile];
    [fm removeItemAtPath:destPath error:nil];
    return KartPadRetroRewindFail(error, 62, @"Could not write a mod destination file.");
  }
  uint64_t written = 0;
  BOOL ok = YES;
  NSError *ioErr = nil;
  @try {
    while (YES) {
      @autoreleasepool {
        NSError *readErr = nil;
        NSData *chunk = [reader readDataUpToLength:65536 error:&readErr];
        if (readErr != nil) {
          ioErr = readErr;
          ok = NO;
          break;
        }
        if (chunk.length == 0) break;
        const uint64_t chunkLen = (uint64_t)chunk.length;
        if (chunkLen > maxFileBytes - written || chunkLen > maxRemainingBytes - written) {
          if (limitExceededOut != nullptr) *limitExceededOut = YES;
          ok = NO;
          break;
        }
        NSError *writeErr = nil;
        if (![writer writeData:chunk error:&writeErr]) {
          ioErr = writeErr;
          ok = NO;
          break;
        }
        written += chunkLen;
      }
    }
  } @finally {
    [reader closeFile];
    [writer closeFile];
  }
  if (!ok) {
    if (ioErr != nil && error != nullptr) *error = ioErr;
    [fm removeItemAtPath:destPath error:nil];
    return NO;
  }
  if (bytesWrittenOut != nullptr) *bytesWrittenOut = written;
  return YES;
}

static NSMutableSet<NSString *> *KartPadActiveModStagingDirs(void) {
  static NSMutableSet<NSString *> *active = nil;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    active = [NSMutableSet set];
  });
  return active;
}

static void KartPadPruneStaleModDirsLocked(NSSet<NSString *> *activeIds) {
  NSFileManager *fm = NSFileManager.defaultManager;
  NSSet<NSString *> *inFlightStaging = KartPadActiveModStagingDirs();
  NSString *support = KartPadRetroRewindSupportRoot();
  NSArray<NSString *> *supportItems = [fm contentsOfDirectoryAtPath:support error:nil];
  for (NSString *item in supportItems) {
    if ([item hasPrefix:@"RetroRewindMods.import-"] && ![inFlightStaging containsObject:item]) {
      [fm removeItemAtPath:[support stringByAppendingPathComponent:item] error:nil];
    }
  }
  NSString *packs = KartPadModsPacksDir();
  NSArray<NSString *> *packItems = [fm contentsOfDirectoryAtPath:packs error:nil];
  for (NSString *item in packItems) {
    if (![activeIds containsObject:item]) {
      [fm removeItemAtPath:[packs stringByAppendingPathComponent:item] error:nil];
    }
  }
}

+ (NSDictionary *)retroRewindModsState {
  NSRecursiveLock *lock = KartPadModsLock();
  [lock lock];
  @try {
  NSData *data = [NSData dataWithContentsOfFile:KartPadModsManifestPath()];
  if (data == nil) {
    return @{@"enabled" : @NO, @"mods" : @[], @"enabledCount" : @0};
  }
  id parsed = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  if (![parsed isKindOfClass:NSDictionary.class]) {
    return @{@"enabled" : @NO, @"mods" : @[], @"enabledCount" : @0};
  }
  BOOL enabled = [parsed[@"enabled"] boolValue];
  NSArray *rawMods = [parsed[@"mods"] isKindOfClass:NSArray.class] ? parsed[@"mods"] : @[];
  NSMutableArray<NSDictionary *> *validMods = [NSMutableArray array];
  NSUInteger enabledCount = 0;
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *packs = KartPadModsPacksDir();
  for (id item in rawMods) {
    if (![item isKindOfClass:NSDictionary.class]) continue;
    NSString *modId = [item[@"id"] isKindOfClass:NSString.class] ? item[@"id"] : nil;
    if (!KartPadIsValidModId(modId)) continue;
    NSString *packDir = [packs stringByAppendingPathComponent:modId];
    BOOL isDir = NO;
    if (![fm fileExistsAtPath:packDir isDirectory:&isDir] || !isDir) continue;
    BOOL modEnabled = [item[@"enabled"] isKindOfClass:NSNumber.class] ? [item[@"enabled"] boolValue] : YES;
    NSString *version = [item[@"configVersion"] isKindOfClass:NSString.class] ? item[@"configVersion"] : @"";
    if (version.length && ![version isEqualToString:self.requiredPackVersion]) modEnabled = NO;
    BOOL hasDisc = [item[@"hasDisc"] boolValue];
    BOOL hasByName = [item[@"hasByName"] boolValue];
    if (modEnabled && (hasDisc || hasByName)) enabledCount += 1;
    [validMods addObject:@{
      @"id" : modId,
      @"name" : ([item[@"name"] isKindOfClass:NSString.class] && [item[@"name"] length] > 0) ? item[@"name"] : modId,
      @"enabled" : @(modEnabled),
      @"configVersion" : version,
      @"files" : @([item[@"files"] unsignedIntegerValue]),
      @"bytes" : @([item[@"bytes"] unsignedLongLongValue]),
      @"hasDisc" : @(hasDisc),
      @"hasByName" : @(hasByName),
    }];
  }
  return @{
    @"enabled" : @(enabled),
    @"mods" : validMods,
    @"enabledCount" : @(enabledCount),
  };
  } @finally {
    [lock unlock];
  }
}

+ (NSString *)retroRewindModsMenuDetail {
  NSDictionary *state = self.retroRewindModsState;
  BOOL enabled = [state[@"enabled"] boolValue];
  NSArray *mods = state[@"mods"];
  NSUInteger total = mods.count;
  if (total == 0) return enabled ? @"On · No mods" : @"Off";
  NSUInteger active = [state[@"enabledCount"] unsignedIntegerValue];
  NSString *unit = total == 1 ? @"mod" : @"mods";
  return enabled
      ? [NSString stringWithFormat:@"On · %lu of %lu %@", (unsigned long)active, (unsigned long)total, unit]
      : [NSString stringWithFormat:@"Off · %lu %@", (unsigned long)total, unit];
}

+ (BOOL)setRetroRewindModsEnabled:(BOOL)enabled error:(NSError **)error {
  NSRecursiveLock *lock = KartPadModsLock();
  [lock lock];
  @try {
    NSDictionary *state = self.retroRewindModsState;
    return KartPadWriteModsState(enabled, state[@"mods"], error);
  } @finally {
    [lock unlock];
  }
}

+ (BOOL)setRetroRewindModId:(NSString *)modId enabled:(BOOL)enabled error:(NSError **)error {
  NSRecursiveLock *lock = KartPadModsLock();
  [lock lock];
  @try {
    NSDictionary *state = self.retroRewindModsState;
    NSMutableArray<NSDictionary *> *mods = [NSMutableArray array];
    BOOL found = NO;
    for (NSDictionary *mod in state[@"mods"]) {
      if ([mod[@"id"] isEqualToString:modId]) {
        if (enabled && [mod[@"configVersion"] length] &&
            ![mod[@"configVersion"] isEqualToString:self.requiredPackVersion]) {
          return KartPadRetroRewindFail(error, 64, @"Import a text mod made for this version of Retro Rewind.");
        }
        NSMutableDictionary *copy = [mod mutableCopy];
        copy[@"enabled"] = @(enabled);
        [mods addObject:copy];
        found = YES;
      } else {
        [mods addObject:mod];
      }
    }
    if (!found) return KartPadRetroRewindFail(error, 61, @"That mod is no longer installed.");
    return KartPadWriteModsState([state[@"enabled"] boolValue], mods, error);
  } @finally {
    [lock unlock];
  }
}

+ (BOOL)removeRetroRewindModId:(NSString *)modId error:(NSError **)error {
  NSRecursiveLock *lock = KartPadModsLock();
  [lock lock];
  @try {
    if (!KartPadIsValidModId(modId)) {
      return KartPadRetroRewindFail(error, 61, @"Invalid mod identifier.");
    }
    NSString *packsRoot = KartPadLexicalStandardizedPath(KartPadModsPacksDir());
    NSString *packDir = KartPadLexicalStandardizedPath([KartPadModsPacksDir() stringByAppendingPathComponent:modId]);
    if (packsRoot == nil || packDir == nil ||
        ![[packDir stringByDeletingLastPathComponent] isEqualToString:packsRoot]) {
      return KartPadRetroRewindFail(error, 61, @"Invalid mod path.");
    }
    NSDictionary *state = self.retroRewindModsState;
    NSMutableArray<NSDictionary *> *mods = [NSMutableArray array];
    for (NSDictionary *mod in state[@"mods"]) {
      if (![mod[@"id"] isEqualToString:modId]) [mods addObject:mod];
    }
    [NSFileManager.defaultManager removeItemAtPath:packDir error:nil];
    BOOL masterEnabled = mods.count > 0 ? [state[@"enabled"] boolValue] : NO;
    return KartPadWriteModsState(masterEnabled, mods, error);
  } @finally {
    [lock unlock];
  }
}

+ (NSUInteger)removeAllRetroRewindMods:(NSError **)error {
  NSRecursiveLock *lock = KartPadModsLock();
  [lock lock];
  @try {
    NSDictionary *state = self.retroRewindModsState;
    NSUInteger count = [state[@"mods"] count];
    [NSFileManager.defaultManager removeItemAtPath:self.retroRewindModsRootPath error:nil];
    KartPadPruneStaleModDirsLocked([NSSet set]);
    KartPadRewriteOverlayRootsInConfig(NO, error);
    return count;
  } @finally {
    [lock unlock];
  }
}

+ (nullable NSDictionary *)importRetroRewindModFromURL:(NSURL *)url error:(NSError **)error {
  BOOL accessed = [url startAccessingSecurityScopedResource];
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *modId = [NSUUID.UUID.UUIDString.lowercaseString substringToIndex:12];
  NSString *stagingName = [NSString stringWithFormat:@"RetroRewindMods.import-%@", modId];
  NSString *stagingDir = [KartPadRetroRewindSupportRoot() stringByAppendingPathComponent:stagingName];
  {
    NSRecursiveLock *lock = KartPadModsLock();
    [lock lock];
    [KartPadActiveModStagingDirs() addObject:stagingName];
    [lock unlock];
  }
  @try {
    if (KartPadURLIsSymlink(url)) {
      KartPadRetroRewindFail(error, 62, @"Symbolic links are not supported.");
      return nil;
    }
    BOOL isDirectory = NO;
    if (![fm fileExistsAtPath:url.path isDirectory:&isDirectory]) {
      KartPadRetroRewindFail(error, 62, @"The selected mod file or folder could not be found.");
      return nil;
    }
    if (![fm createDirectoryAtPath:stagingDir withIntermediateDirectories:YES attributes:nil error:error]) {
      return nil;
    }

    NSString *modName = [url.lastPathComponent stringByDeletingPathExtension];
    if (modName.length == 0) modName = url.lastPathComponent ?: @"Retro Rewind Mod";
    __block NSUInteger importedFiles = 0;
    __block NSUInteger skippedFiles = 0;
    __block uint64_t importedBytes = 0;
    __block BOOL hasDisc = NO;
    __block BOOL hasByName = NO;
    NSSet<NSString *> *codeExts = KartPadModCodeExtensions();
    NSMutableSet<NSString *> *configs = [NSMutableSet set];
    NSString *stagingPrefix = KartPadLexicalPrefix(stagingDir);

    NSString *(^resolveDestPath)(NSString *, NSArray<NSString *> *, NSError **) =
        ^NSString *(NSString *bucket, NSArray<NSString *> *relParts, NSError **pathErr) {
      NSString *config = KartPadModConfigName(relParts.lastObject);
      if (config) {
        if ([configs containsObject:config]) {
          KartPadRetroRewindFail(pathErr, 64, @"The mod contains a duplicate Retro Rewind config.");
          return nil;
        }
        [configs addObject:config];
      }
      NSString *dest = [stagingDir stringByAppendingPathComponent:bucket];
      for (NSString *part in relParts) {
        if (KartPadStringHasNul(part) || [part containsString:@"/"] || [part containsString:@"\\"] ||
            [part isEqualToString:@".."] || [part isEqualToString:@"."]) {
          KartPadRetroRewindFail(pathErr, 63, @"The mod contains an unsafe path.");
          return nil;
        }
        dest = [dest stringByAppendingPathComponent:part];
      }
      NSString *canonicalDest = KartPadLexicalStandardizedPath(dest);
      if (stagingPrefix == nil || canonicalDest == nil || ![canonicalDest hasPrefix:stagingPrefix]) {
        KartPadRetroRewindFail(pathErr, 63, @"The mod contains an unsafe path.");
        return nil;
      }
      return canonicalDest;
    };

    if (isDirectory) {
      NSDirectoryEnumerator<NSString *> *enumerator = [fm enumeratorAtPath:url.path];
      NSUInteger entryCount = 0;
      NSError *loopError = nil;
      for (NSString *relative in enumerator) {
        BOOL abortLoop = NO;
        @autoreleasepool {
          entryCount += 1;
          if (entryCount > kKartPadMaxModFiles) {
            loopError = KartPadRetroRewindError(63, @"This mod exceeds KartPad's size or file-count limit.");
            abortLoop = YES;
          } else {
            NSString *sourcePath = [url.path stringByAppendingPathComponent:relative];
            NSURL *sourceURL = [NSURL fileURLWithPath:sourcePath];
            if (KartPadURLIsSymlink(sourceURL)) {
              [enumerator skipDescendants];
              skippedFiles += 1;
            } else {
              NSDictionary *attrs = [fm attributesOfItemAtPath:sourcePath error:nil];
              NSString *fileType = attrs[NSFileType];
              NSArray<NSString *> *rawParts = relative.pathComponents;
              if ([fileType isEqualToString:NSFileTypeDirectory]) {
                if (rawParts.count >= kKartPadMaxArchiveDepth) [enumerator skipDescendants];
              } else if ([fileType isEqualToString:NSFileTypeRegular]) {
                if (rawParts.count > kKartPadMaxArchiveDepth || KartPadStringHasNul(relative)) {
                  skippedFiles += 1;
                } else {
                  NSString *ext = relative.pathExtension.lowercaseString;
                  if ([codeExts containsObject:ext] && !KartPadModConfigName(rawParts.lastObject)) {
                    loopError = KartPadRetroRewindError(64, kKartPadCodeModUnsupportedMessage);
                    abortLoop = YES;
                  } else if ([ext isEqualToString:@"xml"]) {
                    NSNumber *xmlSize = nil;
                    [sourceURL getResourceValue:&xmlSize forKey:NSURLFileSizeKey error:nil];
                    uint64_t fsize = xmlSize != nil ? xmlSize.unsignedLongLongValue : [attrs fileSize];
                    NSData *xmlData = nil;
                    if (fsize > 0 && fsize <= kKartPadMaxXmlScanBytes) {
                      xmlData = [NSData dataWithContentsOfFile:sourcePath options:0 error:nil];
                    }
                    if (xmlData != nil && KartPadXmlHasMemoryPatch(xmlData)) {
                      loopError = KartPadRetroRewindError(64, kKartPadCodeModUnsupportedMessage);
                      abortLoop = YES;
                    } else {
                      skippedFiles += 1;
                    }
                  } else {
                    NSString *bucket = nil;
                    NSArray<NSString *> *relParts = nil;
                    if (!KartPadClassifyModEntry(rawParts, &bucket, &relParts)) {
                      skippedFiles += 1;
                    } else {
                      NSNumber *sizeNum = nil;
                      [sourceURL getResourceValue:&sizeNum forKey:NSURLFileSizeKey error:nil];
                      uint64_t fsize = sizeNum != nil ? sizeNum.unsignedLongLongValue : [attrs fileSize];
                      BOOL isSilent = [rawParts.lastObject.lowercaseString hasSuffix:@".silent"];
                      if (KartPadModConfigName(relParts.lastObject) && (fsize == 0 || fsize > kartpad::retro_rewind::MaxConfigTextBytes)) {
                        loopError = KartPadRetroRewindError(64, @"A Retro Rewind config must be nonempty and at most 1 MB.");
                        abortLoop = YES;
                      } else if ((!isSilent && fsize == 0) || fsize > kKartPadMaxModFileBytes) {
                        skippedFiles += 1;
                      } else if (importedFiles >= kKartPadMaxModFiles ||
                                 importedBytes > kKartPadMaxModTotalBytes - fsize) {
                        loopError = KartPadRetroRewindError(63, @"This mod exceeds KartPad's size or file-count limit.");
                        abortLoop = YES;
                      } else {
                        NSString *dest = resolveDestPath(bucket, relParts, &loopError);
                        if (dest == nil ||
                            ![fm createDirectoryAtPath:dest.stringByDeletingLastPathComponent
                           withIntermediateDirectories:YES attributes:nil error:&loopError]) {
                          abortLoop = YES;
                        } else {
                          uint64_t writtenBytes = 0;
                          BOOL limitExceeded = NO;
                          NSError *streamErr = nil;
                          if (!KartPadStreamFileToPath(
                                  sourcePath, dest, KartPadModFileLimit(relParts.lastObject),
                                  kKartPadMaxModTotalBytes - importedBytes,
                                  &writtenBytes, &limitExceeded, &streamErr)) {
                            loopError = limitExceeded
                                ? KartPadRetroRewindError(63, @"This mod exceeds KartPad's size or file-count limit.")
                                : (streamErr ?: KartPadRetroRewindError(62, @"Could not copy a mod file."));
                            abortLoop = YES;
                          } else if (!isSilent && writtenBytes == 0) {
                            [fm removeItemAtPath:dest error:nil];
                            skippedFiles += 1;
                          } else {
                            importedFiles += 1;
                            importedBytes += writtenBytes;
                            if ([bucket isEqualToString:@"disc"]) hasDisc = YES;
                            else hasByName = YES;
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
        if (abortLoop) {
          if (error != nullptr) *error = loopError;
          [fm removeItemAtPath:stagingDir error:nil];
          return nil;
        }
      }
    } else if ([url.pathExtension.lowercaseString isEqualToString:@"zip"]) {
      void *reader = mz_zip_reader_create();
      if (reader == nullptr || mz_zip_reader_open_file(reader, url.fileSystemRepresentation) != MZ_OK) {
        if (reader != nullptr) mz_zip_reader_delete(&reader);
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 65, @"That mod ZIP could not be opened.");
        return nil;
      }
      BOOL abortCode = NO;
      NSError *innerErr = nil;
      NSUInteger entryCount = 0;
      for (int32_t status = mz_zip_reader_goto_first_entry(reader);
           status == MZ_OK;
           status = mz_zip_reader_goto_next_entry(reader)) {
        @autoreleasepool {
          entryCount += 1;
          if (entryCount > kKartPadMaxModFiles) {
            KartPadRetroRewindFail(&innerErr, 63, @"This mod exceeds KartPad's size or file-count limit.");
            break;
          }
          mz_zip_file *info = nullptr;
          if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK || info == nullptr ||
              info->filename == nullptr) {
            skippedFiles += 1;
            continue;
          }
          if (mz_zip_attrib_is_symlink(info->external_fa, info->version_madeby) == MZ_OK) {
            skippedFiles += 1;
            continue;
          }
          if (mz_zip_reader_entry_is_dir(reader) == MZ_OK) continue;
          if (KartPadBytesHaveNul(info->filename, info->filename_size)) {
            skippedFiles += 1;
            continue;
          }
          NSString *raw = [[NSString alloc] initWithBytes:info->filename length:info->filename_size
                                                 encoding:NSUTF8StringEncoding];
          if (raw == nil || KartPadStringHasNul(raw)) { skippedFiles += 1; continue; }
          NSArray<NSString *> *parts = [[raw stringByReplacingOccurrencesOfString:@"\\" withString:@"/"]
              componentsSeparatedByString:@"/"];
          if (parts.count > kKartPadMaxArchiveDepth) { skippedFiles += 1; continue; }
          NSString *ext = parts.lastObject.pathExtension.lowercaseString;
          if ([codeExts containsObject:ext] && !KartPadModConfigName(parts.lastObject)) {
            abortCode = YES;
            break;
          }
          if ((info->flag & MZ_ZIP_FLAG_ENCRYPTED) != 0 || info->uncompressed_size < 0) {
            skippedFiles += 1;
            continue;
          }
          if ([ext isEqualToString:@"xml"]) {
            if ((uint64_t)info->uncompressed_size <= kKartPadMaxXmlScanBytes) {
              NSData *xmlBuf = KartPadReadBoundedZipEntry(
                  reader, info->uncompressed_size, kKartPadMaxXmlScanBytes);
              if (xmlBuf != nil && KartPadXmlHasMemoryPatch(xmlBuf)) {
                abortCode = YES;
                break;
              }
            }
            skippedFiles += 1;
            continue;
          }
          NSString *bucket = nil;
          NSArray<NSString *> *relParts = nil;
          if (!KartPadClassifyModEntry(parts, &bucket, &relParts)) {
            skippedFiles += 1;
            continue;
          }
          NSString *leafLower = parts.lastObject.lowercaseString ?: @"";
          BOOL isSilentMarker = [leafLower hasSuffix:@".silent"];
          const uint64_t declaredSize = (uint64_t)info->uncompressed_size;
          if (KartPadModConfigName(relParts.lastObject) && (declaredSize == 0 || declaredSize > kartpad::retro_rewind::MaxConfigTextBytes)) {
            KartPadRetroRewindFail(&innerErr, 64, @"A Retro Rewind config must be nonempty and at most 1 MB.");
            break;
          }
          if ((!isSilentMarker && declaredSize == 0) || declaredSize > kKartPadMaxModFileBytes) {
            skippedFiles += 1;
            continue;
          }
          if (importedFiles >= kKartPadMaxModFiles ||
              importedBytes > kKartPadMaxModTotalBytes - declaredSize) {
            KartPadRetroRewindFail(&innerErr, 63, @"This mod exceeds KartPad's size or file-count limit.");
            break;
          }
          NSString *dest = resolveDestPath(bucket, relParts, &innerErr);
          if (dest == nil) break;
          if (![fm createDirectoryAtPath:dest.stringByDeletingLastPathComponent
             withIntermediateDirectories:YES attributes:nil error:&innerErr]) {
            break;
          }
          uint64_t writtenBytes = 0;
          BOOL limitExceeded = NO;
          NSError *streamErr = nil;
          if (!KartPadStreamZipEntryToFile(
                  reader, info->uncompressed_size, dest,
                  KartPadModFileLimit(relParts.lastObject), kKartPadMaxModTotalBytes - importedBytes,
                  &writtenBytes, &limitExceeded, &streamErr)) {
            if (limitExceeded) {
              KartPadRetroRewindFail(&innerErr, 63, @"This mod exceeds KartPad's size or file-count limit.");
              break;
            }
            if (streamErr != nil) {
              innerErr = streamErr;
              break;
            }
            skippedFiles += 1;
            continue;
          }
          if (!isSilentMarker && writtenBytes == 0) {
            [fm removeItemAtPath:dest error:nil];
            skippedFiles += 1;
            continue;
          }
          importedFiles += 1;
          importedBytes += writtenBytes;
          if ([bucket isEqualToString:@"disc"]) hasDisc = YES;
          else hasByName = YES;
        }
      }
      mz_zip_reader_close(reader);
      mz_zip_reader_delete(&reader);
      if (abortCode) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 64, kKartPadCodeModUnsupportedMessage);
        return nil;
      }
      if (innerErr != nil) {
        [fm removeItemAtPath:stagingDir error:nil];
        if (error != nullptr) *error = innerErr;
        return nil;
      }
    } else {
      if (KartPadURLIsSymlink(url) || KartPadStringHasNul(url.lastPathComponent)) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 63, @"The selected mod file is not supported.");
        return nil;
      }
      NSString *ext = url.pathExtension.lowercaseString;
      if ([codeExts containsObject:ext] && !KartPadModConfigName(url.lastPathComponent)) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 64, kKartPadCodeModUnsupportedMessage);
        return nil;
      }
      NSNumber *sizeNum = nil;
      [url getResourceValue:&sizeNum forKey:NSURLFileSizeKey error:nil];
      const uint64_t fileSize = sizeNum != nil ? sizeNum.unsignedLongLongValue : 0;
      if ([ext isEqualToString:@"xml"]) {
        NSData *xmlData = (sizeNum != nil && fileSize <= kKartPadMaxXmlScanBytes)
            ? [NSData dataWithContentsOfURL:url options:0 error:nil] : nil;
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 64,
            (xmlData != nil && KartPadXmlHasMemoryPatch(xmlData))
                ? kKartPadCodeModUnsupportedMessage
                : @"Choose a mod folder, .zip archive, or Wii asset override file (.szs, .brres, .brstm, etc.).");
        return nil;
      }
      if (sizeNum == nil || fileSize > KartPadModFileLimit(url.lastPathComponent)) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 63, @"This mod exceeds KartPad's size or file-count limit.");
        return nil;
      }
      NSString *bucket = nil;
      NSArray<NSString *> *relParts = nil;
      if (!KartPadClassifyModEntry(@[url.lastPathComponent], &bucket, &relParts)) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 66,
            @"No supported Mario Kart Wii asset overrides (.szs, .brres, .brlyt, .bmg, .brstm, etc.) were found.");
        return nil;
      }
      NSString *dest = resolveDestPath(bucket, relParts, error);
      if (dest == nil ||
          ![fm createDirectoryAtPath:dest.stringByDeletingLastPathComponent
         withIntermediateDirectories:YES attributes:nil error:error]) {
        [fm removeItemAtPath:stagingDir error:nil];
        return nil;
      }
      uint64_t writtenBytes = 0;
      BOOL limitExceeded = NO;
      NSError *streamErr = nil;
      if (!KartPadStreamFileToPath(
              url.path, dest, KartPadModFileLimit(url.lastPathComponent),
              kKartPadMaxModTotalBytes - importedBytes,
              &writtenBytes, &limitExceeded, &streamErr)) {
        [fm removeItemAtPath:stagingDir error:nil];
        if (limitExceeded) {
          KartPadRetroRewindFail(error, 63, @"This mod exceeds KartPad's size or file-count limit.");
        } else if (error != nullptr) {
          *error = streamErr ?: KartPadRetroRewindError(62, @"Could not copy the selected mod file.");
        }
        return nil;
      }
      BOOL isSilent = [url.lastPathComponent.lowercaseString hasSuffix:@".silent"];
      if (!isSilent && writtenBytes == 0) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 66,
            @"No supported Mario Kart Wii asset overrides (.szs, .brres, .brlyt, .bmg, .brstm, etc.) were found.");
        return nil;
      }
      importedFiles += 1;
      importedBytes += writtenBytes;
      if ([bucket isEqualToString:@"disc"]) hasDisc = YES;
      else hasByName = YES;
    }

    for (NSString *name in configs) {
      NSString *relative = [@"Binaries" stringByAppendingPathComponent:name];
      NSString *base = [self.installedRootPath stringByAppendingPathComponent:relative];
      NSString *edit = [[stagingDir stringByAppendingPathComponent:@"disc"] stringByAppendingPathComponent:relative];
      if (![self.installedVersion isEqualToString:self.requiredVersion] ||
          !kartpad::retro_rewind::IsConfigTextOverride(base.fileSystemRepresentation, edit.fileSystemRepresentation)) {
        [fm removeItemAtPath:stagingDir error:nil];
        KartPadRetroRewindFail(error, 64, [NSString stringWithFormat:
            @"Install the matching Retro Rewind pack and choose a text-only edit of its %@.", name]);
        return nil;
      }
    }

    if (importedFiles == 0) {
      [fm removeItemAtPath:stagingDir error:nil];
      KartPadRetroRewindFail(error, 66,
          @"No supported Mario Kart Wii asset overrides (.szs, .brres, .brlyt, .bmg, .brstm, etc.) were found.");
      return nil;
    }

    NSRecursiveLock *lock = KartPadModsLock();
    [lock lock];
    @try {
      NSString *packsDir = KartPadModsPacksDir();
      if (![fm createDirectoryAtPath:packsDir withIntermediateDirectories:YES attributes:nil error:error]) {
        [fm removeItemAtPath:stagingDir error:nil];
        return nil;
      }
      NSString *finalPackDir = [packsDir stringByAppendingPathComponent:modId];
      if (![fm moveItemAtPath:stagingDir toPath:finalPackDir error:error]) {
        [fm removeItemAtPath:stagingDir error:nil];
        return nil;
      }

      NSDictionary *entry = @{
        @"id" : modId,
        @"name" : modName,
        @"enabled" : @YES,
        @"configVersion" : configs.count ? self.requiredPackVersion : @"",
        @"files" : @(importedFiles),
        @"bytes" : @(importedBytes),
        @"hasDisc" : @(hasDisc),
        @"hasByName" : @(hasByName),
      };
      NSDictionary *prev = self.retroRewindModsState;
      NSMutableArray<NSDictionary *> *updated = [prev[@"mods"] mutableCopy];
      [updated addObject:entry];
      if (!KartPadWriteModsState(YES, updated, error)) {
        [fm removeItemAtPath:finalPackDir error:nil];
        return nil;
      }
      return @{@"mod" : entry, @"skipped" : @(skippedFiles)};
    } @finally {
      [lock unlock];
    }
  } @finally {
    NSRecursiveLock *lock = KartPadModsLock();
    [lock lock];
    [KartPadActiveModStagingDirs() removeObject:stagingName];
    [lock unlock];
    if (accessed) [url stopAccessingSecurityScopedResource];
  }
}

+ (BOOL)syncRetroRewindModsForRetroRewindSelected:(BOOL)retroRewind error:(NSError **)error {
  NSRecursiveLock *lock = KartPadModsLock();
  [lock lock];
  @try {
    NSDictionary *state = self.retroRewindModsState;
    NSMutableSet<NSString *> *activeIds = [NSMutableSet set];
    for (NSDictionary *mod in state[@"mods"]) {
      NSString *modId = mod[@"id"];
      if (modId.length > 0) [activeIds addObject:modId];
    }
    KartPadPruneStaleModDirsLocked(activeIds);
    BOOL active = retroRewind && [state[@"enabled"] boolValue] && [state[@"enabledCount"] unsignedIntegerValue] > 0;
    if (!KartPadWriteModsState([state[@"enabled"] boolValue], state[@"mods"], error)) {
      return NO;
    }
    return KartPadRewriteOverlayRootsInConfig(active, error);
  } @finally {
    [lock unlock];
  }
}

+ (BOOL)skipUnreadyPipelinesEnabled {
  NSString *text = [NSString stringWithContentsOfFile:KartPadTextureConfigPath()
                                             encoding:NSUTF8StringEncoding
                                                error:nil];
  return text.length == 0 ? YES : KartPadParseVideoBoolConfig(text, @"skip_unready_pipelines", YES);
}

+ (BOOL)setSkipUnreadyPipelinesEnabled:(BOOL)enabled error:(NSError **)error {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *support = KartPadRetroRewindSupportRoot();
  if (![files createDirectoryAtPath:support withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }
  NSString *configPath = KartPadTextureConfigPath();
  NSString *existing = [NSString stringWithContentsOfFile:configPath encoding:NSUTF8StringEncoding error:nil] ?: @"";
  NSString *updated = KartPadWithVideoBoolConfig(existing, @"skip_unready_pipelines", enabled);
  if ([updated isEqualToString:existing]) return YES;
  return [updated writeToFile:configPath atomically:YES encoding:NSUTF8StringEncoding error:error];
}

+ (BOOL)disableCopyFilterEnabled {
  NSString *text = [NSString stringWithContentsOfFile:KartPadTextureConfigPath()
                                             encoding:NSUTF8StringEncoding
                                                error:nil];
  return text.length == 0 ? YES : KartPadParseVideoBoolConfig(text, @"disable_copy_filter", YES);
}

+ (BOOL)setDisableCopyFilterEnabled:(BOOL)disabled error:(NSError **)error {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *support = KartPadRetroRewindSupportRoot();
  if (![files createDirectoryAtPath:support withIntermediateDirectories:YES attributes:nil error:error]) {
    return NO;
  }
  NSString *configPath = KartPadTextureConfigPath();
  NSString *existing = [NSString stringWithContentsOfFile:configPath encoding:NSUTF8StringEncoding error:nil] ?: @"";
  NSString *updated = KartPadWithVideoBoolConfig(existing, @"disable_copy_filter", disabled);
  if ([updated isEqualToString:existing]) return YES;
  return [updated writeToFile:configPath atomically:YES encoding:NSUTF8StringEncoding error:error];
}

+ (NSDictionary *)shaderCacheStats {
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *root = KartPadRendererCacheRoot();
  NSArray<NSString *> *driverBases = @[ @"dawn_cache.db", @"dawn_cache_wiicompiled.db" ];
  NSArray<NSString *> *shaderBases = @[ @"pipeline_cache.db", @"pipeline_cache_wiicompiled.db" ];
  NSArray<NSString *> *suffixes = @[ @"", @"-wal", @"-shm", @"-journal" ];
  uint64_t driverBytes = 0, shaderBytes = 0;
  for (NSString *base in driverBases) {
    for (NSString *suffix in suffixes) {
      NSDictionary *attrs = [fm attributesOfItemAtPath:[root stringByAppendingPathComponent:[base stringByAppendingString:suffix]] error:nil];
      if (attrs != nil) driverBytes += [attrs fileSize];
    }
  }
  for (NSString *base in shaderBases) {
    for (NSString *suffix in suffixes) {
      NSDictionary *attrs = [fm attributesOfItemAtPath:[root stringByAppendingPathComponent:[base stringByAppendingString:suffix]] error:nil];
      if (attrs != nil) shaderBytes += [attrs fileSize];
    }
  }
  NSString *driverText = KartPadFormatCacheBytes(driverBytes);
  NSString *shaderText = KartPadFormatCacheBytes(shaderBytes);
  NSString *detail = (driverBytes + shaderBytes == 0)
      ? @"No cached shaders yet"
      : [NSString stringWithFormat:@"Metal: %@ · Shaders: %@", driverText, shaderText];
  return @{
    @"driverBytes" : @(driverBytes),
    @"shaderBytes" : @(shaderBytes),
    @"driverLabel" : driverText,
    @"shaderLabel" : shaderText,
    @"detail" : detail,
  };
}

static NSString *const kKartPadPendingShaderCacheClearKey = @"KartPadPendingShaderCacheClear";

+ (void)scheduleDriverShaderCacheClear {
  NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
  if (![[defaults stringForKey:kKartPadPendingShaderCacheClearKey] isEqualToString:@"all"]) {
    [defaults setObject:@"driver" forKey:kKartPadPendingShaderCacheClearKey];
    [defaults synchronize];
  }
}

+ (void)scheduleAllShaderCachesClear {
  NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
  [defaults setObject:@"all" forKey:kKartPadPendingShaderCacheClearKey];
  [defaults synchronize];
}

+ (nullable NSString *)pendingShaderCacheClearMode {
  return [NSUserDefaults.standardUserDefaults stringForKey:kKartPadPendingShaderCacheClearKey];
}

+ (NSUInteger)applyPendingShaderCacheClear {
  NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
  NSString *mode = [defaults stringForKey:kKartPadPendingShaderCacheClearKey];
  if (mode.length == 0) return 0;
  [defaults removeObjectForKey:kKartPadPendingShaderCacheClearKey];
  [defaults synchronize];
  if ([mode isEqualToString:@"all"]) {
    return [self clearAllShaderCaches];
  }
  return [self clearDriverShaderCache];
}

+ (NSUInteger)clearDriverShaderCache {
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *root = KartPadRendererCacheRoot();
  NSArray<NSString *> *driverBases = @[ @"dawn_cache.db", @"dawn_cache_wiicompiled.db" ];
  NSArray<NSString *> *suffixes = @[ @"", @"-wal", @"-shm", @"-journal" ];
  NSUInteger removed = 0;
  for (NSString *base in driverBases) {
    for (NSString *suffix in suffixes) {
      NSString *path = [root stringByAppendingPathComponent:[base stringByAppendingString:suffix]];
      if ([fm fileExistsAtPath:path] && [fm removeItemAtPath:path error:nil]) removed += 1;
    }
  }
  return removed;
}

+ (NSUInteger)clearAllShaderCaches {
  NSUInteger removed = [self clearDriverShaderCache];
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *root = KartPadRendererCacheRoot();
  NSArray<NSString *> *shaderBases = @[ @"pipeline_cache.db", @"pipeline_cache_wiicompiled.db" ];
  NSArray<NSString *> *suffixes = @[ @"", @"-wal", @"-shm", @"-journal" ];
  for (NSString *base in shaderBases) {
    for (NSString *suffix in suffixes) {
      NSString *path = [root stringByAppendingPathComponent:[base stringByAppendingString:suffix]];
      if ([fm fileExistsAtPath:path] && [fm removeItemAtPath:path error:nil]) removed += 1;
    }
  }
  return removed;
}

@end
