#import "KartPadRetroRewindInstaller.h"

#import <CommonCrypto/CommonDigest.h>
#import <TargetConditionals.h>

#include "kartpad/retro_rewind/archive_path.h"
#include "kartpad/retro_rewind/archive_scan.h"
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
        output = output.stringByStandardizingPath;
        NSString *safePrefix = [stageRoot.stringByStandardizingPath
            stringByAppendingString:@"/"];
        if (![output hasPrefix:safePrefix]) {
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
        ![response.URL isEqual:url] || ![response isKindOfClass:NSHTTPURLResponse.class] ||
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
    NSNumber *size = nil;
    [url getResourceValue:&size forKey:NSURLFileSizeKey error:nil];
    NSData *data = size.unsignedLongLongValue <= kKartPadMaxMusicBytes
        ? [NSData dataWithContentsOfURL:url options:0 error:nil] : nil;
    if (KartPadWriteRetroMusic(directory, url.lastPathComponent, data)) *added = 1; else *skipped = 1;
    return YES;
  }

  void *reader = mz_zip_reader_create();
  if (reader == nullptr || mz_zip_reader_open_file(reader, url.fileSystemRepresentation) != MZ_OK) {
    if (reader != nullptr) mz_zip_reader_delete(&reader);
    return KartPadRetroRewindFail(error, 38, @"That ZIP could not be opened.");
  }
  for (int32_t status = mz_zip_reader_goto_first_entry(reader); status == MZ_OK;
       status = mz_zip_reader_goto_next_entry(reader)) {
    mz_zip_file *info = nullptr;
    if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK || info == nullptr ||
        info->filename == nullptr || mz_zip_reader_entry_is_dir(reader) == MZ_OK) continue;
    NSString *path = [[NSString alloc] initWithBytes:info->filename length:info->filename_size
                                            encoding:NSUTF8StringEncoding];
    NSString *name = [path stringByReplacingOccurrencesOfString:@"\\" withString:@"/"].lastPathComponent;
    if (path == nil || [path containsString:@"__MACOSX"] ||
        ![name.lowercaseString hasSuffix:@".brstm"]) continue;
    NSData *data = nil;
    if ((uint64_t)info->uncompressed_size >= 4 &&
        (uint64_t)info->uncompressed_size <= kKartPadMaxMusicBytes &&
        (info->flag & MZ_ZIP_FLAG_ENCRYPTED) == 0) {
      NSMutableData *buffer = [NSMutableData dataWithLength:(NSUInteger)info->uncompressed_size];
      if (mz_zip_reader_entry_save_buffer(reader, buffer.mutableBytes, (int32_t)buffer.length) == MZ_OK)
        data = buffer;
    }
    if (KartPadWriteRetroMusic(directory, name, data)) *added += 1; else *skipped += 1;
  }
  mz_zip_reader_close(reader);
  mz_zip_reader_delete(&reader);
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

BOOL KartPadParseTextureReplacementsConfig(NSString *configText) {
  BOOL inVideo = NO;
  BOOL enabled = NO;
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
    if (![key isEqualToString:@"texture_replacements"]) continue;
    NSString *val = [trimmed substringFromIndex:eq.location + 1];
    NSRange hash = [val rangeOfString:@"#"];
    if (hash.location != NSNotFound) val = [val substringToIndex:hash.location];
    val = [val stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if ([val isEqualToString:@"true"]) enabled = YES;
    else if ([val isEqualToString:@"false"]) enabled = NO;
  }
  return enabled;
}

NSString *KartPadWithTextureReplacementsConfig(NSString *configText, BOOL enabled) {
  NSString *value = enabled ? @"true" : @"false";
  NSMutableArray<NSString *> *lines = configText.length == 0
      ? [NSMutableArray array]
      : [[configText componentsSeparatedByString:@"\n"] mutableCopy];
  NSInteger videoHeader = -1;
  NSInteger videoEnd = (NSInteger)lines.count;
  NSInteger existingKey = -1;
  for (NSInteger i = 0; i < (NSInteger)lines.count; ++i) {
    NSString *trimmed = [lines[(NSUInteger)i] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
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
      if ([uncommented hasPrefix:@"texture_replacements"]) {
        NSString *rest = [[uncommented substringFromIndex:[@"texture_replacements" length]]
            stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
        if ([rest hasPrefix:@"="]) existingKey = i;
      }
    }
  }
  NSString *replacementLine = [NSString stringWithFormat:@"texture_replacements = %@", value];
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

NSArray<NSString *> *KartPadNormalizedTextureRelativeParts(NSArray<NSString *> *rawParts) {
  if (rawParts.count == 0) return nil;
  NSUInteger start = 0;
  for (NSUInteger i = 0; i < rawParts.count; ++i) {
    NSString *part = rawParts[i];
    if (part.length == 0 || [part isEqualToString:@"."] || [part isEqualToString:@".."] ||
        [part containsString:@"/"] || [part containsString:@"\\"] ||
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
  target = target.stringByStandardizingPath;
  NSString *safePrefix = [rootPath.stringByStandardizingPath stringByAppendingString:@"/"];
  if (![target hasPrefix:safePrefix]) return NO;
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
  NSUInteger count = self.textureReplacementCount;
  NSString *state = enabled ? @"On" : @"Off";
  if (count == 0) return state;
  return [NSString stringWithFormat:@"%@ · %lu %@", state, (unsigned long)count,
          count == 1 ? @"texture" : @"textures"];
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
    BOOL isDirectory = NO;
    if (![files fileExistsAtPath:url.path isDirectory:&isDirectory]) {
      return KartPadRetroRewindFail(error, 41, @"The selected texture source could not be opened.");
    }

    if (isDirectory) {
      NSDirectoryEnumerator<NSString *> *enumerator = [files enumeratorAtPath:url.path];
      NSUInteger totalImported = 0;
      for (NSString *relative in enumerator) {
        if (totalImported >= kKartPadMaxTextureFilesPerImport) break;
        NSString *sourcePath = [url.path stringByAppendingPathComponent:relative];
        NSDictionary *attrs = [files attributesOfItemAtPath:sourcePath error:nil];
        if (![attrs[NSFileType] isEqualToString:NSFileTypeRegular]) continue;
        NSArray<NSString *> *rawParts = relative.pathComponents;
        NSArray<NSString *> *normalized = KartPadNormalizedTextureRelativeParts(rawParts);
        if (normalized == nil) { *skipped += 1; continue; }
        BOOL isMip = NO;
        if (![self isValidTextureReplacementFilename:normalized.lastObject isSidecarMip:&isMip]) {
          *skipped += 1;
          continue;
        }
        uint64_t size = [attrs fileSize];
        NSData *data = size > 0 && size <= kKartPadMaxTextureFileBytes
            ? [NSData dataWithContentsOfFile:sourcePath options:0 error:nil] : nil;
        if (KartPadWriteTextureEntry(destination, normalized, data)) {
          totalImported += 1;
          if (!isMip) *added += 1;
        } else {
          *skipped += 1;
        }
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
      BOOL isMip = NO;
      if (![self isValidTextureReplacementFilename:url.lastPathComponent isSidecarMip:&isMip]) {
        return KartPadRetroRewindFail(error, 42,
            @"Texture files must use the Dolphin/WiiCompiled tex1_<W>x<H>_<hash>_<format>.png/.dds name.");
      }
      NSNumber *size = nil;
      [url getResourceValue:&size forKey:NSURLFileSizeKey error:nil];
      NSData *data = size.unsignedLongLongValue > 0 && size.unsignedLongLongValue <= kKartPadMaxTextureFileBytes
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

    void *reader = mz_zip_reader_create();
    if (reader == nullptr || mz_zip_reader_open_file(reader, url.fileSystemRepresentation) != MZ_OK) {
      if (reader != nullptr) mz_zip_reader_delete(&reader);
      return KartPadRetroRewindFail(error, 43, @"That ZIP could not be opened.");
    }
    NSUInteger totalImported = 0;
    for (int32_t status = mz_zip_reader_goto_first_entry(reader);
         status == MZ_OK && totalImported < kKartPadMaxTextureFilesPerImport;
         status = mz_zip_reader_goto_next_entry(reader)) {
      mz_zip_file *info = nullptr;
      if (mz_zip_reader_entry_get_info(reader, &info) != MZ_OK || info == nullptr ||
          info->filename == nullptr || mz_zip_reader_entry_is_dir(reader) == MZ_OK) continue;
      NSString *raw = [[NSString alloc] initWithBytes:info->filename length:info->filename_size
                                             encoding:NSUTF8StringEncoding];
      if (raw == nil) { *skipped += 1; continue; }
      NSString *slashPath = [raw stringByReplacingOccurrencesOfString:@"\\" withString:@"/"];
      NSArray<NSString *> *rawParts = [slashPath componentsSeparatedByString:@"/"];
      NSMutableArray<NSString *> *nonEmpty = [NSMutableArray array];
      for (NSString *part in rawParts) {
        if (part.length > 0) [nonEmpty addObject:part];
      }
      NSArray<NSString *> *normalized = KartPadNormalizedTextureRelativeParts(nonEmpty);
      if (normalized == nil) { *skipped += 1; continue; }
      BOOL isMip = NO;
      if (![self isValidTextureReplacementFilename:normalized.lastObject isSidecarMip:&isMip]) {
        *skipped += 1;
        continue;
      }
      NSData *data = nil;
      if ((uint64_t)info->uncompressed_size >= 4 &&
          (uint64_t)info->uncompressed_size <= kKartPadMaxTextureFileBytes &&
          (info->flag & MZ_ZIP_FLAG_ENCRYPTED) == 0) {
        NSMutableData *buffer = [NSMutableData dataWithLength:(NSUInteger)info->uncompressed_size];
        if (mz_zip_reader_entry_save_buffer(reader, buffer.mutableBytes, (int32_t)buffer.length) == MZ_OK) {
          data = buffer;
        }
      }
      if (KartPadWriteTextureEntry(destination, normalized, data)) {
        totalImported += 1;
        if (!isMip) *added += 1;
      } else {
        *skipped += 1;
      }
    }
    mz_zip_reader_close(reader);
    mz_zip_reader_delete(&reader);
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

@end
