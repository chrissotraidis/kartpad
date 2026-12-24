#import "KartPadMiiManager.h"
#import <TargetConditionals.h>

#if TARGET_OS_OSX && !defined(KARTPAD_MII_MANAGER_TESTING)
#include "runtime_config.h"
#endif

#include "kartpad/mii/mii_database.h"
#include "kartpad/mii/player_identity.h"

#include <span>
#include <cstdlib>
#include <vector>

NSString *const KartPadMiiManagerErrorDomain = @"dev.kartpad.mii-manager";

namespace {

NSString *SupportRoot() {
#if defined(KARTPAD_MII_MANAGER_TESTING)
  const char *root = std::getenv("KARTPAD_MII_TEST_SUPPORT_ROOT");
  if (root == nullptr || root[0] != '/') std::abort();
  return [NSString stringWithUTF8String:root];
#elif TARGET_OS_OSX
  // Match the shell and runtime, including portable.txt/UserData. Never apply
  // another installation's pending identity changes during portable startup.
  const auto root = RuntimeConfigFile::ApplicationDataDirectory().string();
  return [NSString stringWithUTF8String:root.c_str()];
#else
  return [[NSHomeDirectory() stringByAppendingPathComponent:
      @"Library/Application Support"] stringByAppendingPathComponent:@"KartPad"];
#endif
}

NSString *DatabasePath() {
  return [SupportRoot() stringByAppendingPathComponent:
      @"NAND/shared2/menu/FaceLib/RFL_DB.dat"];
}

NSString *PendingGhostPath() { return [SupportRoot() stringByAppendingPathComponent:@"PendingGhost.plist"]; }

NSString *PendingPath() {
  return [SupportRoot() stringByAppendingPathComponent:@"PendingRFL_DB.dat"];
}

NSString *RetroSavePath(NSString *fallbackRelative, NSString *subpath) {
#if TARGET_OS_OSX && !defined(KARTPAD_MII_MANAGER_TESTING)
  const RuntimeUserConfig config = RuntimeConfigFile::LoadConfigFile();
  if (config.retroRewindRoot && !config.retroRewindRoot->empty()) {
    std::filesystem::path root(*config.retroRewindRoot);
    if (root.is_relative()) {
      root = RuntimeConfigFile::ResolveConfigPath().parent_path() / root;
    }
    const std::filesystem::path saveBase =
        (root / ".." / "riivolution" / "save").lexically_normal();
    NSString *resolved = [NSString stringWithUTF8String:saveBase.string().c_str()];
    if (resolved.length > 0) {
      return [resolved stringByAppendingPathComponent:subpath];
    }
  }
#else
  (void)subpath;
#endif
  return [SupportRoot() stringByAppendingPathComponent:fallbackRelative];
}

NSArray<NSDictionary<NSString *, NSString *> *> *SaveLocations() {
  NSString *support = SupportRoot();
  return @[
    @{
      @"identifier": @"original",
      @"title": @"Original Mario Kart Wii",
      @"path": [support stringByAppendingPathComponent:
          @"NAND/title/00010004/524d4350/data/rksys.dat"],
      @"backup": @"rksys-nand",
    },
    @{
      @"identifier": @"retro_rewind",
      @"title": @"Retro Rewind",
      @"path": RetroSavePath(
          @"RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat",
          @"RetroWFC/RMCP/rksys.dat"),
      @"backup": @"rksys-retro-rewind",
    },
    @{
      @"identifier": @"retro_rewind_separate",
      @"title": @"Retro Rewind (Separate Save)",
      @"path": RetroSavePath(
          @"RetroRewind/riivolution/save/RetroWFC2/RMCP/rksys.dat",
          @"RetroWFC2/RMCP/rksys.dat"),
      @"backup": @"rksys-retro-rewind-separate",
    },
  ];
}

NSString *PendingIdentityPath() {
  return [SupportRoot() stringByAppendingPathComponent:
      @"PendingPlayerIdentity.plist"];
}

NSString *PendingLicensePath() {
  return [SupportRoot() stringByAppendingPathComponent:
      @"PendingLicenseChange.plist"];
}

NSDictionary<NSString *, NSString *> *SaveLocation(NSString *identifier) {
  for (NSDictionary<NSString *, NSString *> *location in SaveLocations()) {
    if ([location[@"identifier"] isEqualToString:identifier]) return location;
  }
  return nil;
}

NSError *ManagerError(NSInteger code, const std::string& message) {
  NSString *description = [NSString stringWithUTF8String:message.c_str()];
  if (description.length == 0) description = @"Unknown Mii database error.";
  return [NSError errorWithDomain:KartPadMiiManagerErrorDomain code:code
                         userInfo:@{NSLocalizedDescriptionKey: description}];
}

NSData *ReadWorkingDatabase(NSError **error) {
  NSString *path = [NSFileManager.defaultManager fileExistsAtPath:PendingPath()]
      ? PendingPath() : DatabasePath();
  NSData *data = [NSData dataWithContentsOfFile:path
                                       options:NSDataReadingMappedIfSafe
                                         error:error];
  if (data == nil && error != nullptr && *error == nil) {
    *error = ManagerError(1,
        "No Mii database exists yet. Start Mario Kart Wii once, then try again.");
  }
  return data;
}

std::span<const uint8_t> Bytes(NSData *data) {
  return {static_cast<const uint8_t *>(data.bytes), data.length};
}

BOOL WritePending(std::vector<uint8_t>& database, NSError **error) {
  NSData *data = [NSData dataWithBytes:database.data() length:database.size()];
  if (![NSFileManager.defaultManager createDirectoryAtPath:SupportRoot()
                                withIntermediateDirectories:YES
                                                 attributes:nil error:error]) {
    return NO;
  }
  return [data writeToFile:PendingPath() options:NSDataWritingAtomic error:error];
}

BOOL ValidateData(NSData *data, NSError **error) {
  const auto validation = kartpad::mii::ValidateDatabase(Bytes(data));
  if (!validation) {
    if (error != nullptr) *error = ManagerError(2, validation.message);
    return NO;
  }
  return YES;
}

BOOL ValidateSaveData(NSData *data, NSError **error) {
  const auto validation = kartpad::mii::ValidateRksys(Bytes(data));
  if (!validation) {
    if (error != nullptr) *error = ManagerError(5, validation.message);
    return NO;
  }
  return YES;
}

NSData *PlayerNameData(NSString *name, NSError **error) {
  NSString *trimmed = [name stringByTrimmingCharactersInSet:
      NSCharacterSet.whitespaceAndNewlineCharacterSet];
  if (trimmed.length == 0 || trimmed.length > 10) {
    if (error != nullptr) {
      *error = ManagerError(6,
          "A player name must contain 1 to 10 characters.");
    }
    return nil;
  }
  NSData *encoded = [trimmed dataUsingEncoding:NSUTF16BigEndianStringEncoding
                           allowLossyConversion:NO];
  if (encoded == nil || encoded.length == 0 || encoded.length > 20) {
    if (error != nullptr) {
      *error = ManagerError(7,
          "The player name contains an unsupported character.");
    }
    return nil;
  }
  return encoded;
}

BOOL ReadCreateId(NSData *data,
                  std::array<uint8_t, kartpad::mii::kCreateIdByteSize>& result,
                  NSError **error) {
  if (data.length != result.size()) {
    if (error != nullptr) {
      *error = ManagerError(12, "The selected license identity is invalid.");
    }
    return NO;
  }
  std::copy_n(static_cast<const uint8_t *>(data.bytes), result.size(),
              result.begin());
  return YES;
}

BOOL BackupFile(NSString *source, NSString *folder, NSString *name,
                NSString *stamp, NSError **error) {
  NSFileManager *files = NSFileManager.defaultManager;
  if (![files fileExistsAtPath:source]) return YES;
  NSString *backups = [SupportRoot() stringByAppendingPathComponent:folder];
  if (![files createDirectoryAtPath:backups withIntermediateDirectories:YES
                         attributes:nil error:error]) {
    return NO;
  }
  NSString *backup = [backups stringByAppendingPathComponent:
      [NSString stringWithFormat:@"%@-%@.dat", name, stamp]];
  return [files copyItemAtPath:source toPath:backup error:error];
}

} // namespace

NSArray<NSDictionary<NSString *, id> *> *KartPadMiiRecords(NSError **error) {
  NSData *data = ReadWorkingDatabase(error);
  if (data == nil || !ValidateData(data, error)) return @[];

  NSMutableArray<NSDictionary<NSString *, id> *> *result = [NSMutableArray array];
  for (const auto& record : kartpad::mii::ListMiis(Bytes(data))) {
    NSString *name = [NSString stringWithUTF8String:record.name.c_str()];
    NSString *creator = [NSString stringWithUTF8String:record.creatorName.c_str()];
    const auto createIdBytes = kartpad::mii::MiiCreateId(Bytes(data), record.slot);
    NSData *createIdData = [NSData dataWithBytes:createIdBytes.data()
                                          length:createIdBytes.size()];
    [result addObject:@{
      @"slot": @(record.slot),
      @"name": name.length > 0 ? name : @"Unnamed Mii",
      @"creator": creator.length > 0 ? creator : @"Unknown",
      @"favoriteColor": @(record.favoriteColor),
      @"createId": @(record.createId),
      @"createIdBytes": createIdData,
    }];
  }
  return result;
}

NSArray<NSDictionary<NSString *, id> *> *KartPadLicenseRecords(NSError **error) {
  NSMutableArray<NSDictionary<NSString *, id> *> *result = [NSMutableArray array];
  NSFileManager *files = NSFileManager.defaultManager;
  NSDictionary *identity = [NSDictionary dictionaryWithContentsOfFile:PendingIdentityPath()];
  NSDictionary *license = [NSDictionary dictionaryWithContentsOfFile:PendingLicensePath()];
  NSData *databaseData = [NSData dataWithContentsOfFile:DatabasePath()];
  const auto databaseBytes = Bytes(databaseData);
  const auto miis = kartpad::mii::ListMiis(databaseBytes);
  for (NSDictionary<NSString *, NSString *> *location in SaveLocations()) {
    NSString *path = location[@"path"];
    if (![files fileExistsAtPath:path]) continue;
    NSData *saveData = [NSData dataWithContentsOfFile:path
                                              options:NSDataReadingMappedIfSafe
                                                error:error];
    if (saveData == nil || !ValidateSaveData(saveData, error)) return @[];
    for (const auto& record : kartpad::mii::ListLicenses(Bytes(saveData))) {
      NSString *name = [NSString stringWithUTF8String:record.name.c_str()];
      NSData *createId = [NSData dataWithBytes:record.createId.data()
                                        length:record.createId.size()];
      NSString *pendingOperation = @"";
      NSData *pendingName = nil;
      if ([identity[@"createId"] isEqual:createId]) {
        pendingOperation = @"rename";
        pendingName = identity[@"name"];
      }
      if ([license[@"profileIdentifier"] isEqual:location[@"identifier"]] &&
          [license[@"slot"] isEqual:@(record.slot)] &&
          [license[@"createId"] isEqual:createId]) {
        pendingOperation = license[@"operation"] ?: @"";
        pendingName = license[@"name"];
      }
      if (![pendingOperation isKindOfClass:NSString.class]) pendingOperation = @"";
      if ([pendingName isKindOfClass:NSData.class] &&
          kartpad::mii::ValidateUtf16BigEndianName(Bytes(pendingName))) {
        name = [[NSString alloc] initWithData:pendingName
                                    encoding:NSUTF16BigEndianStringEncoding];
      }
      [result addObject:@{
        @"profileIdentifier": location[@"identifier"],
        @"profileTitle": location[@"title"],
        @"slot": @(record.slot),
        @"name": name.length > 0 ? name : @"Unnamed",
        @"createId": createId,
        @"pendingOperation": pendingOperation,
        @"missingLinkedMii": @(!std::any_of(miis.begin(), miis.end(), [&](const auto& mii) {
          return kartpad::mii::MiiCreateId(databaseBytes, mii.slot) == record.createId;
        })),
      }];
    }
  }
  return result;
}

static BOOL KartPadHasPendingProfileTransferManifest(void);

static BOOL KartPadHasConflictingNonMiiPendingChanges(void) {
  NSFileManager *files = NSFileManager.defaultManager;
  return [files fileExistsAtPath:PendingIdentityPath()] ||
         [files fileExistsAtPath:PendingLicensePath()] ||
         [files fileExistsAtPath:PendingGhostPath()] ||
         KartPadHasPendingSaveRestore() ||
         KartPadHasPendingRetroRating() ||
         KartPadHasPendingRetroFriend() ||
         KartPadHasPendingRetroGhost() ||
         KartPadHasPendingProfileTransferManifest();
}

BOOL KartPadStageMiiImport(NSData *miiData, NSString **name, NSError **error) {
  if (KartPadHasConflictingNonMiiPendingChanges()) {
    if (error != nullptr) *error = ManagerError(13,
        "Fully close and reopen KartPad to apply the pending data change first.");
    return NO;
  }
  NSData *databaseData = ReadWorkingDatabase(error);
  if (databaseData == nil || !ValidateData(databaseData, error)) return NO;

  std::vector<uint8_t> database(
      static_cast<const uint8_t *>(databaseData.bytes),
      static_cast<const uint8_t *>(databaseData.bytes) + databaseData.length);
  const auto mii = Bytes(miiData);
  const auto result = kartpad::mii::ImportMii(database, mii);
  if (!result) {
    if (error != nullptr) *error = ManagerError(3, result.message);
    return NO;
  }
  if (name != nullptr) {
    const std::string decoded = kartpad::mii::ReadMiiName(mii, 0x02);
    *name = [NSString stringWithUTF8String:decoded.c_str()];
  }
  return WritePending(database, error);
}

BOOL KartPadStageMiiRemoval(NSUInteger slot, NSError **error) {
  if (KartPadHasConflictingNonMiiPendingChanges()) {
    if (error != nullptr) *error = ManagerError(13,
        "Fully close and reopen KartPad to apply the pending data change first.");
    return NO;
  }
  if (slot >= kartpad::mii::kMaximumMiiSlots) {
    if (error != nullptr) *error = ManagerError(4, "The selected Mii slot is invalid.");
    return NO;
  }
  NSData *databaseData = ReadWorkingDatabase(error);
  if (databaseData == nil || !ValidateData(databaseData, error)) return NO;
  const auto createId = kartpad::mii::MiiCreateId(Bytes(databaseData), slot);
  NSData *identity = [NSData dataWithBytes:createId.data() length:createId.size()];
  NSError *licenseError = nil;
  for (NSDictionary *license in KartPadLicenseRecords(&licenseError)) {
    if ([license[@"createId"] isEqual:identity]) {
      if (error != nullptr) *error = ManagerError(20,
          "This Mii is linked to an existing license. Change the license first.");
      return NO;
    }
  }
  if (licenseError != nil) {
    if (error != nullptr) *error = licenseError;
    return NO;
  }

  std::vector<uint8_t> database(
      static_cast<const uint8_t *>(databaseData.bytes),
      static_cast<const uint8_t *>(databaseData.bytes) + databaseData.length);
  const auto result = kartpad::mii::RemoveMii(database, slot);
  if (!result) {
    if (error != nullptr) *error = ManagerError(4, result.message);
    return NO;
  }
  return WritePending(database, error);
}

BOOL KartPadStagePlayerName(NSUInteger slot, NSString *name,
                           NSUInteger *updatedLicenses, NSError **error) {
  if (updatedLicenses != nullptr) *updatedLicenses = 0;
  if (KartPadHasPendingMiiChanges()) {
    if (error != nullptr) *error = ManagerError(13,
        "Fully close and reopen KartPad to apply the pending identity change first.");
    return NO;
  }
  NSData *nameData = PlayerNameData(name, error);
  if (nameData == nil) return NO;

  NSData *databaseData = ReadWorkingDatabase(error);
  if (databaseData == nil || !ValidateData(databaseData, error)) return NO;
  std::vector<uint8_t> database(
      static_cast<const uint8_t *>(databaseData.bytes),
      static_cast<const uint8_t *>(databaseData.bytes) + databaseData.length);
  if (slot >= kartpad::mii::kMaximumMiiSlots) {
    if (error != nullptr) {
      *error = ManagerError(8, "The selected Mii slot is invalid.");
    }
    return NO;
  }
  const auto createId = kartpad::mii::MiiCreateId(database, slot);
  const auto renamed = kartpad::mii::RenameMii(
      database, slot, Bytes(nameData));
  if (!renamed) {
    if (error != nullptr) *error = ManagerError(8, renamed.message);
    return NO;
  }

  std::size_t changed = 0;
  for (NSDictionary<NSString *, NSString *> *location in SaveLocations()) {
    NSString *path = location[@"path"];
    if (![NSFileManager.defaultManager fileExistsAtPath:path]) continue;
    NSData *saveData = [NSData dataWithContentsOfFile:path
                                             options:NSDataReadingMappedIfSafe
                                               error:error];
    if (saveData == nil || !ValidateSaveData(saveData, error)) return NO;
    std::vector<uint8_t> save(
        static_cast<const uint8_t *>(saveData.bytes),
        static_cast<const uint8_t *>(saveData.bytes) + saveData.length);
    std::size_t saveChanged = 0;
    const auto saveResult = kartpad::mii::RenameMatchingLicenses(
        save, createId, Bytes(nameData), saveChanged);
    if (!saveResult) {
      if (error != nullptr) *error = ManagerError(9, saveResult.message);
      return NO;
    }
    changed += saveChanged;
  }

  NSData *createIdData = [NSData dataWithBytes:createId.data()
                                         length:createId.size()];
  NSDictionary *identity = @{
    @"createId": createIdData,
    @"name": nameData,
  };
  NSData *identityData = [NSPropertyListSerialization
      dataWithPropertyList:identity format:NSPropertyListBinaryFormat_v1_0
                   options:0 error:error];
  if (identityData == nil ||
      ![identityData writeToFile:PendingIdentityPath()
                         options:NSDataWritingAtomic error:error]) return NO;
  if (!WritePending(database, error)) {
    [NSFileManager.defaultManager removeItemAtPath:PendingIdentityPath()
                                             error:nil];
    return NO;
  }
  if (updatedLicenses != nullptr) *updatedLicenses = changed;
  return YES;
}

static NSData *SelectedMiiName(NSUInteger slot, NSData *expectedId, NSError **error) {
  if (slot >= kartpad::mii::kMaximumMiiSlots) {
    if (error != nullptr) *error = ManagerError(20, "The selected Mii slot is invalid.");
    return nil;
  }
  std::array<uint8_t, kartpad::mii::kCreateIdByteSize> identity{};
  if (!ReadCreateId(expectedId, identity, error)) return nil;
  NSData *data = [NSData dataWithContentsOfFile:DatabasePath() options:0 error:error];
  if (data == nil || !ValidateData(data, error)) return nil;
  for (const auto& record : kartpad::mii::ListMiis(Bytes(data))) {
    if (record.slot == slot && kartpad::mii::MiiCreateId(Bytes(data), slot) == identity) {
      NSData *name = [[NSString stringWithUTF8String:record.name.c_str()]
          dataUsingEncoding:NSUTF16BigEndianStringEncoding];
      const auto validation = kartpad::mii::ValidateUtf16BigEndianName(Bytes(name));
      if (!validation) {
        if (error != nullptr) *error = ManagerError(21, validation.message);
        return nil;
      }
      return name;
    }
  }
  if (error != nullptr) *error = ManagerError(20,
      "The selected Mii changed. Reopen Player Identity and choose it again.");
  return nil;
}

static BOOL KartPadStageLicenseChange(NSString *profileIdentifier,
                                     NSUInteger slot, NSData *createIdData,
                                     NSString *operation, NSString *name,
                                     NSError **error,
                                     NSUInteger selectedSlot = NSNotFound,
                                     NSData *selectedId = nil) {
  NSFileManager *files = NSFileManager.defaultManager;
  if (KartPadHasPendingMiiChanges()) {
    if (error != nullptr) {
      *error = ManagerError(13,
          "Restart KartPad to apply the pending identity change first.");
    }
    return NO;
  }
  NSDictionary<NSString *, NSString *> *location =
      SaveLocation(profileIdentifier);
  if (location == nil || slot >= kartpad::mii::kRksysLicenseCount) {
    if (error != nullptr) {
      *error = ManagerError(14, "The selected license location is invalid.");
    }
    return NO;
  }
  std::array<uint8_t, kartpad::mii::kCreateIdByteSize> createId{};
  if (!ReadCreateId(createIdData, createId, error)) return NO;

  NSData *nameData = nil;
  if ([operation isEqualToString:@"rename"]) {
    nameData = PlayerNameData(name, error);
    if (nameData == nil) return NO;
  } else if ([operation isEqualToString:@"mii"]) {
    nameData = SelectedMiiName(selectedSlot, selectedId, error);
    if (nameData == nil) return NO;
  } else if (![operation isEqualToString:@"delete"]) {
    if (error != nullptr) {
      *error = ManagerError(15, "The requested license change is invalid.");
    }
    return NO;
  }

  NSData *saveData = [NSData dataWithContentsOfFile:location[@"path"]
                                            options:NSDataReadingMappedIfSafe
                                              error:error];
  if (saveData == nil || !ValidateSaveData(saveData, error)) return NO;
  BOOL found = NO;
  for (const auto& record : kartpad::mii::ListLicenses(Bytes(saveData))) {
    if (record.slot == slot && record.createId == createId) {
      found = YES;
      break;
    }
  }
  if (!found) {
    if (error != nullptr) {
      *error = ManagerError(16,
          "The selected license changed. Reopen Player Identity and try again.");
    }
    return NO;
  }

  NSMutableDictionary *intent = [@{
    @"operation": operation,
    @"profileIdentifier": profileIdentifier,
    @"slot": @(slot),
    @"createId": createIdData,
  } mutableCopy];
  if (nameData != nil) intent[@"name"] = nameData;
  if ([operation isEqualToString:@"mii"]) {
    intent[@"miiSlot"] = @(selectedSlot);
    intent[@"miiCreateId"] = selectedId;
  }
  NSData *intentData = [NSPropertyListSerialization
      dataWithPropertyList:intent format:NSPropertyListBinaryFormat_v1_0
                   options:0 error:error];
  if (intentData == nil ||
      ![files createDirectoryAtPath:SupportRoot()
         withIntermediateDirectories:YES attributes:nil error:error] ||
      ![intentData writeToFile:PendingLicensePath()
                        options:NSDataWritingAtomic error:error]) return NO;

  if ([operation isEqualToString:@"rename"] && [files fileExistsAtPath:DatabasePath()]) {
    NSData *databaseData = [NSData dataWithContentsOfFile:DatabasePath()
                                                   options:NSDataReadingMappedIfSafe
                                                     error:error];
    if (databaseData == nil || !ValidateData(databaseData, error)) {
      [files removeItemAtPath:PendingLicensePath() error:nil];
      return NO;
    }
    std::vector<uint8_t> database(
        static_cast<const uint8_t *>(databaseData.bytes),
        static_cast<const uint8_t *>(databaseData.bytes) + databaseData.length);
    BOOL renamedMii = NO;
    for (const auto& record : kartpad::mii::ListMiis(database)) {
      if (kartpad::mii::MiiCreateId(database, record.slot) != createId) continue;
      const auto renamed = kartpad::mii::RenameMii(
          database, record.slot, Bytes(nameData));
      if (!renamed) {
        [files removeItemAtPath:PendingLicensePath() error:nil];
        if (error != nullptr) *error = ManagerError(17, renamed.message);
        return NO;
      }
      renamedMii = YES;
      break;
    }
    if (renamedMii && !WritePending(database, error)) {
      [files removeItemAtPath:PendingLicensePath() error:nil];
      return NO;
    }
  }
  return YES;
}

BOOL KartPadStageLicenseRename(NSString *profileIdentifier, NSUInteger slot,
                              NSData *createId, NSString *name,
                              NSError **error) {
  return KartPadStageLicenseChange(profileIdentifier, slot, createId,
                                   @"rename", name, error);
}

BOOL KartPadStageLicenseMii(NSString *profileIdentifier, NSUInteger slot,
                           NSData *createId, NSUInteger miiSlot, NSData *miiCreateId,
                           NSError **error) {
  return KartPadStageLicenseChange(profileIdentifier, slot, createId,
                                   @"mii", nil, error, miiSlot, miiCreateId);
}

BOOL KartPadStageLicenseDeletion(NSString *profileIdentifier, NSUInteger slot,
                                NSData *createId, NSError **error) {
  return KartPadStageLicenseChange(profileIdentifier, slot, createId,
                                   @"delete", nil, error);
}

static BOOL KartPadApplyPendingGhost(NSError **error);
static BOOL KartPadApplyPendingSaveRestore(NSError **error);
static BOOL KartPadApplyPendingRetroRating(NSError **error);
static BOOL KartPadApplyPendingRetroFriend(NSError **error);

BOOL KartPadApplyPendingMiiDatabase(NSError **error) {
  if (!KartPadApplyPendingSaveRestore(error)) return NO;
  if (!KartPadApplyPendingRetroRating(error)) return NO;
  if (!KartPadApplyPendingRetroFriend(error)) return NO;
  if (!KartPadApplyPendingGhost(error)) return NO;
  NSString *pending = PendingPath();
  NSString *pendingIdentity = PendingIdentityPath();
  NSString *pendingLicense = PendingLicensePath();
  NSFileManager *files = NSFileManager.defaultManager;
  const BOOL hasDatabase = [files fileExistsAtPath:pending];
  const BOOL hasIdentity = [files fileExistsAtPath:pendingIdentity];
  const BOOL hasLicense = [files fileExistsAtPath:pendingLicense];
  if (!hasDatabase && !hasIdentity && !hasLicense) return YES;

  NSData *pendingData = nil;
  if (hasDatabase) {
    pendingData = [NSData dataWithContentsOfFile:pending
                                         options:NSDataReadingMappedIfSafe
                                           error:error];
    if (pendingData == nil || !ValidateData(pendingData, error)) return NO;
  }
  NSMutableArray<NSDictionary<NSString *, id> *> *saveChanges =
      [NSMutableArray array];
  if (hasIdentity) {
    NSData *identityData = [NSData dataWithContentsOfFile:pendingIdentity
                                                  options:0 error:error];
    id propertyList = identityData == nil ? nil :
        [NSPropertyListSerialization propertyListWithData:identityData
                                                  options:0 format:nil
                                                    error:error];
    NSDictionary *identity = [propertyList isKindOfClass:NSDictionary.class]
        ? propertyList : nil;
    NSData *createId = [identity[@"createId"] isKindOfClass:NSData.class]
        ? identity[@"createId"] : nil;
    NSData *name = [identity[@"name"] isKindOfClass:NSData.class]
        ? identity[@"name"] : nil;
    if (createId.length != kartpad::mii::kCreateIdByteSize ||
        name.length == 0 || name.length > kartpad::mii::kMiiNameByteSize ||
        (name.length % 2) != 0) {
      if (error != nullptr) {
        *error = ManagerError(10, "The pending player identity is invalid.");
      }
      return NO;
    }
    std::array<uint8_t, kartpad::mii::kCreateIdByteSize> createIdBytes{};
    std::copy_n(static_cast<const uint8_t *>(createId.bytes),
                createIdBytes.size(), createIdBytes.begin());
    for (NSDictionary<NSString *, NSString *> *location in SaveLocations()) {
      NSString *path = location[@"path"];
      if (![files fileExistsAtPath:path]) continue;
      NSData *saveData = [NSData dataWithContentsOfFile:path
                                                options:NSDataReadingMappedIfSafe
                                                  error:error];
      if (saveData == nil || !ValidateSaveData(saveData, error)) return NO;
      std::vector<uint8_t> updatedSave(
          static_cast<const uint8_t *>(saveData.bytes),
          static_cast<const uint8_t *>(saveData.bytes) + saveData.length);
      std::size_t changedLicenses = 0;
      const auto renameResult = kartpad::mii::RenameMatchingLicenses(
          updatedSave, createIdBytes, Bytes(name), changedLicenses);
      if (!renameResult) {
        if (error != nullptr) *error = ManagerError(11, renameResult.message);
        return NO;
      }
      if (changedLicenses > 0) {
        [saveChanges addObject:@{
          @"path": path,
          @"backup": location[@"backup"],
          @"data": [NSData dataWithBytes:updatedSave.data()
                                    length:updatedSave.size()],
        }];
      }
    }
  }
  if (hasLicense) {
    NSData *intentData = [NSData dataWithContentsOfFile:pendingLicense
                                                options:0 error:error];
    id propertyList = intentData == nil ? nil :
        [NSPropertyListSerialization propertyListWithData:intentData
                                                  options:0 format:nil
                                                    error:error];
    NSDictionary *intent = [propertyList isKindOfClass:NSDictionary.class]
        ? propertyList : nil;
    NSString *operation = [intent[@"operation"] isKindOfClass:NSString.class]
        ? intent[@"operation"] : nil;
    NSString *profileIdentifier =
        [intent[@"profileIdentifier"] isKindOfClass:NSString.class]
            ? intent[@"profileIdentifier"] : nil;
    NSNumber *slotNumber = [intent[@"slot"] isKindOfClass:NSNumber.class]
        ? intent[@"slot"] : nil;
    NSData *createIdData = [intent[@"createId"] isKindOfClass:NSData.class]
        ? intent[@"createId"] : nil;
    NSData *nameData = [intent[@"name"] isKindOfClass:NSData.class]
        ? intent[@"name"] : nil;
    NSDictionary<NSString *, NSString *> *location =
        SaveLocation(profileIdentifier);
    std::array<uint8_t, kartpad::mii::kCreateIdByteSize> createId{};
    if (operation == nil || location == nil || slotNumber == nil ||
        slotNumber.unsignedIntegerValue >= kartpad::mii::kRksysLicenseCount ||
        !ReadCreateId(createIdData, createId, error) ||
        ([operation isEqualToString:@"rename"] &&
         (nameData.length == 0 || nameData.length > kartpad::mii::kMiiNameByteSize ||
          (nameData.length % 2) != 0)) ||
        (![operation isEqualToString:@"rename"] &&
         ![operation isEqualToString:@"mii"] &&
         ![operation isEqualToString:@"delete"])) {
      if (error != nullptr && *error == nil) {
        *error = ManagerError(18, "The pending license change is invalid.");
      }
      return NO;
    }
    NSString *path = location[@"path"];
    NSData *saveData = [NSData dataWithContentsOfFile:path
                                              options:NSDataReadingMappedIfSafe
                                                error:error];
    if (saveData == nil || !ValidateSaveData(saveData, error)) return NO;
    std::vector<uint8_t> updatedSave(
        static_cast<const uint8_t *>(saveData.bytes),
        static_cast<const uint8_t *>(saveData.bytes) + saveData.length);
    std::array<uint8_t, kartpad::mii::kCreateIdByteSize> selectedId{};
    if ([operation isEqualToString:@"mii"]) {
      NSNumber *selectedSlot = [intent[@"miiSlot"] isKindOfClass:NSNumber.class] ? intent[@"miiSlot"] : nil;
      NSData *selectedData = [intent[@"miiCreateId"] isKindOfClass:NSData.class] ? intent[@"miiCreateId"] : nil;
      if (selectedSlot == nil || !ReadCreateId(selectedData, selectedId, error)) return NO;
      nameData = SelectedMiiName(selectedSlot.unsignedIntegerValue, selectedData, error);
      if (nameData == nil) return NO;
    }
    const auto result = [operation isEqualToString:@"mii"]
        ? kartpad::mii::SetLicenseMii(updatedSave,
              slotNumber.unsignedIntegerValue, createId, selectedId, Bytes(nameData))
        : [operation isEqualToString:@"rename"]
        ? kartpad::mii::RenameLicense(updatedSave,
              slotNumber.unsignedIntegerValue, createId, Bytes(nameData))
        : kartpad::mii::DeleteLicense(updatedSave,
              slotNumber.unsignedIntegerValue, createId);
    if (!result) {
      if (error != nullptr) *error = ManagerError(19, result.message);
      return NO;
    }
    [saveChanges addObject:@{
      @"path": path,
      @"backup": location[@"backup"],
      @"data": [NSData dataWithBytes:updatedSave.data()
                                length:updatedSave.size()],
    }];
  }

  NSString *database = DatabasePath();
  NSString *stamp = [NSString stringWithFormat:@"%.0f-%@",
      NSDate.date.timeIntervalSince1970, NSUUID.UUID.UUIDString];
  if (hasDatabase &&
      !BackupFile(database, @"MiiBackups", @"RFL_DB", stamp, error)) return NO;
  for (NSDictionary<NSString *, id> *change in saveChanges) {
    if (!BackupFile(change[@"path"], @"SaveBackups", change[@"backup"],
                    stamp, error)) return NO;
  }

  if (hasDatabase) {
    NSString *parent = database.stringByDeletingLastPathComponent;
    if (![files createDirectoryAtPath:parent withIntermediateDirectories:YES
                           attributes:nil error:error] ||
        ![pendingData writeToFile:database options:NSDataWritingAtomic error:error]) {
      return NO;
    }
  }
  for (NSDictionary<NSString *, id> *change in saveChanges) {
    NSString *save = change[@"path"];
    NSString *parent = save.stringByDeletingLastPathComponent;
    NSData *saveData = change[@"data"];
    if (![files createDirectoryAtPath:parent withIntermediateDirectories:YES
                           attributes:nil error:error] ||
        ![saveData writeToFile:save options:NSDataWritingAtomic error:error]) {
      return NO;
    }
  }
  if (hasDatabase && ![files removeItemAtPath:pending error:error]) return NO;
  if (hasIdentity &&
      ![files removeItemAtPath:pendingIdentity error:error]) return NO;
  if (hasLicense &&
      ![files removeItemAtPath:pendingLicense error:error]) return NO;
  return YES;
}

static BOOL KartPadHasPendingProfileTransferManifest(void) {
  return [NSFileManager.defaultManager fileExistsAtPath:
      [SupportRoot() stringByAppendingPathComponent:@"PendingProfileTransfer/manifest.json"]];
}

BOOL KartPadHasPendingMiiChanges(void) {
  return KartPadHasPendingProfileTransferManifest() || KartPadHasPendingSaveRestore() ||
      KartPadHasPendingRetroRating() || KartPadHasPendingRetroFriend() ||
      KartPadHasPendingRetroGhost() || [NSFileManager.defaultManager fileExistsAtPath:PendingGhostPath()] ||
      [NSFileManager.defaultManager fileExistsAtPath:PendingPath()] ||
      [NSFileManager.defaultManager fileExistsAtPath:PendingIdentityPath()] ||
      [NSFileManager.defaultManager fileExistsAtPath:PendingLicensePath()];
}

#include "kartpad/ghost/rkg.h"
#include "kartpad/ghost/retro_transfer.h"

namespace {
kartpad::ghost::retro::TransferStorage RetroGhostStorage() {
  return kartpad::ghost::retro::TransferStorage(SupportRoot().UTF8String);
}
void ValidateRetroSelection(NSDictionary *selection) {
  kartpad::ghost::Require([selection isKindOfClass:NSDictionary.class] &&
      [selection[@"identity"] isKindOfClass:NSString.class] &&
      [selection[@"track"] isKindOfClass:NSNumber.class] &&
      [selection[@"variant"] isKindOfClass:NSNumber.class] &&
      [selection[@"mode"] isKindOfClass:NSNumber.class], "Choose the Retro ghost destination again");
}
}

NSDictionary<NSString *, id> *KartPadRetroGhostCatalog(NSError **error) {
  try {
    const auto catalog = RetroGhostStorage().LoadCatalog();
    NSMutableArray *tracks = [NSMutableArray array];
    for (const auto& track : catalog.tracks) {
      NSMutableArray *variants = [NSMutableArray array];
      for (const auto& variant : track.variants)
        [variants addObject:@{
          @"index": @(variant.index),
          @"label": ([NSString stringWithUTF8String:variant.label.c_str()] ?: @""),
        }];
      [tracks addObject:@{
        @"id": @(track.pulsarId),
        @"label": ([NSString stringWithUTF8String:track.label.c_str()] ?: @"Track"),
        @"variants": variants,
      }];
    }
    return @{
      @"identity": ([NSString stringWithUTF8String:catalog.identity.c_str()] ?: @""),
      @"tracks": tracks,
    };
  } catch (const std::exception& e) { if (error) *error = ManagerError(60, e.what()); return nil; }
}

NSArray<NSDictionary<NSString *, id> *> *KartPadRetroGhostFiles(NSDictionary *selection, NSError **error) {
  try {
    ValidateRetroSelection(selection);
    const auto records = RetroGhostStorage().Exportable([selection[@"track"] unsignedIntValue],
        [selection[@"variant"] unsignedIntValue], [selection[@"mode"] unsignedIntValue],
        [selection[@"identity"] UTF8String]);
    NSMutableArray *result = [NSMutableArray array];
    for (const auto& record : records)
      [result addObject:@{@"filename": ([NSString stringWithUTF8String:record.filename.c_str()] ?: @"Saved ghost"),
          @"data": [NSData dataWithBytes:record.bytes.data() length:record.bytes.size()]}];
    return result;
  } catch (const std::exception& e) { if (error) *error = ManagerError(61, e.what()); return nil; }
}

BOOL KartPadStageRetroGhost(NSData *ghost, NSDictionary *selection, NSError **error) {
  if (KartPadHasPendingMiiChanges()) { if (error) *error = ManagerError(62, "Apply or cancel the pending data change first."); return NO; }
  try {
    ValidateRetroSelection(selection);
    RetroGhostStorage().Stage(std::span<const uint8_t>((const uint8_t*)ghost.bytes, ghost.length),
        [selection[@"track"] unsignedIntValue], [selection[@"variant"] unsignedIntValue],
        [selection[@"mode"] unsignedIntValue], [selection[@"identity"] UTF8String]);
    return YES;
  } catch (const std::exception& e) { if (error) *error = ManagerError(63, e.what()); return NO; }
}

BOOL KartPadHasPendingRetroGhost(void) {
  return [NSFileManager.defaultManager fileExistsAtPath:[SupportRoot() stringByAppendingPathComponent:@"PendingRetroGhost.bin"]];
}
BOOL KartPadCancelPendingRetroGhost(NSError **error) {
  if (!KartPadHasPendingRetroGhost()) return YES;
  try { RetroGhostStorage().Cancel(); return YES; }
  catch (const std::exception& e) { if (error) *error = ManagerError(64, e.what()); return NO; }
}
BOOL KartPadApplyPendingRetroGhost(NSError **error) {
  if (!KartPadHasPendingRetroGhost()) return YES;
  try { RetroGhostStorage().Apply(); return YES; }
  catch (const std::exception& e) { if (error) *error = ManagerError(65, e.what()); return NO; }
}

NSArray<NSDictionary<NSString *, id> *> *KartPadOriginalGhosts(NSUInteger license, NSError **error) {
  if (license >= 4) {
    if (error) *error = ManagerError(40, "Choose a license between 1 and 4.");
    return nil;
  }
  NSData *save = [NSData dataWithContentsOfFile:SaveLocation(@"original")[@"path"] options:0 error:error];
  if (save == nil) return nil;
  try {
    std::span<const uint8_t> bytes((const uint8_t *)save.bytes, save.length);
    kartpad::ghost::ValidateSave(bytes, (unsigned)license);
    NSMutableArray *records = [NSMutableArray array];
    std::string firstGhostError;
    for (bool downloaded : {false, true}) {
      const auto bits = kartpad::ghost::Read32(bytes, 8 + license * 0x8cc0 + (downloaded ? 8 : 4));
      for (unsigned slot = 0; slot < 32; ++slot) if (bits & (1u << slot)) {
        try {
          auto data = kartpad::ghost::Export(bytes, (unsigned)license, slot, downloaded);
          [records addObject:@{@"name": [NSString stringWithFormat:@"%s — %@", kartpad::ghost::CourseNames[slot], downloaded ? @"Downloaded" : @"Personal Best"],
              @"data": [NSData dataWithBytes:data.data() length:data.size()]}];
        } catch (const std::exception& failure) {
          // A corrupt ghost must not prevent exporting another valid slot.
          if (firstGhostError.empty()) firstGhostError = failure.what();
        }
      }
    }
    if (records.count == 0 && !firstGhostError.empty()) {
      if (error) *error = ManagerError(40, ("This license lists saved ghosts, but they could not be exported. " + firstGhostError + ". Your save has not been changed.").c_str());
      return nil;
    }
    return records;
  } catch (const std::exception& e) {
    if (error) *error = ManagerError(40, e.what());
    return nil;
  }
}

BOOL KartPadStageOriginalGhost(NSData *ghost, NSUInteger license, NSError **error) {
  if (license >= 4) {
    if(error) *error=ManagerError(42,"Choose a license between 1 and 4.");
    return NO;
  }
  if (KartPadHasPendingMiiChanges()) {
    if(error) *error=ManagerError(41,"Restart to apply the pending data change first.");
    return NO;
  }
  NSString *path=SaveLocation(@"original")[@"path"];
  NSData *save=[NSData dataWithContentsOfFile:path options:0 error:error];
  if(!save)return NO;
  try {
    auto result=kartpad::ghost::Import(std::span<const uint8_t>((const uint8_t*)save.bytes,save.length),
        std::span<const uint8_t>((const uint8_t*)ghost.bytes,ghost.length),(unsigned)license);
    (void)result;
    NSDictionary *request=@{@"ghost":ghost,@"license":@(license),
        @"identity":[save subdataWithRange:NSMakeRange(8+license*0x8cc0+0x28,8)]};
    NSData *plist=[NSPropertyListSerialization dataWithPropertyList:request format:NSPropertyListBinaryFormat_v1_0 options:0 error:error];
    return plist && [plist writeToFile:PendingGhostPath() options:NSDataWritingAtomic error:error];
  }catch(const std::exception& e){if(error)*error=ManagerError(42,e.what());return NO;}
}

static BOOL KartPadApplyPendingGhost(NSError **error) {
  NSString *pending=PendingGhostPath();
  NSFileManager *files=NSFileManager.defaultManager;
  if(![files fileExistsAtPath:pending])return YES;
  if([files fileExistsAtPath:PendingPath()]||[files fileExistsAtPath:PendingIdentityPath()]||[files fileExistsAtPath:PendingLicensePath()]) {
    if(error)*error=ManagerError(43,"Conflicting pending changes. Existing saves and requests were retained.");return NO;
  }
  NSDictionary *attrs=[files attributesOfItemAtPath:pending error:error];
  if(!attrs || [attrs fileSize]>32*1024){if(error)*error=ManagerError(44,"Invalid pending ghost request.");return NO;}
  NSData *data=[NSData dataWithContentsOfFile:pending options:0 error:error];
  id request=data ? [NSPropertyListSerialization propertyListWithData:data options:0 format:nil error:error] : nil;
  if(![request isKindOfClass:NSDictionary.class]||![request[@"ghost"] isKindOfClass:NSData.class]||![request[@"identity"] isKindOfClass:NSData.class]||![request[@"license"] isKindOfClass:NSNumber.class]){
    if(error && *error==nil)*error=ManagerError(44,"Invalid pending ghost request.");
    return NO;
  }
  NSString *active=SaveLocation(@"original")[@"path"];
  NSData *current=[NSData dataWithContentsOfFile:active options:0 error:error];
  const NSUInteger license=[request[@"license"] unsignedIntegerValue];
  if(license>=4 || current.length!=kartpad::ghost::SaveBytes || ![[current subdataWithRange:NSMakeRange(8+license*0x8cc0+0x28,8)] isEqual:request[@"identity"]]){
    if(error)*error=ManagerError(45,"The selected license changed. Cancel the pending ghost import and choose the license again.");return NO;
  }
  NSData *after=nil;
  try {
    NSData *ghost=request[@"ghost"];
    auto result=kartpad::ghost::Import(std::span<const uint8_t>((const uint8_t*)current.bytes,current.length),std::span<const uint8_t>((const uint8_t*)ghost.bytes,ghost.length),(unsigned)license);
    after=[NSData dataWithBytes:result.data() length:result.size()];
  }catch(const std::exception& e){if(error)*error=ManagerError(46,e.what());return NO;}
  if(![current isEqualToData:after]) {
    if(!BackupFile(active,@"SaveBackups",@"rksys-ghost",NSUUID.UUID.UUIDString,error))return NO;
    if(![after writeToFile:active options:NSDataWritingAtomic error:error])return NO;
  }
  return [files removeItemAtPath:pending error:error];
}

BOOL KartPadHasPendingGhost(void) { return [NSFileManager.defaultManager fileExistsAtPath:PendingGhostPath()]; }
BOOL KartPadCancelPendingGhost(NSError **error) { return !KartPadHasPendingGhost() || [NSFileManager.defaultManager removeItemAtPath:PendingGhostPath() error:error]; }

static NSString *RawSavePendingPath(){return [SupportRoot() stringByAppendingPathComponent:@"PendingSaveRestore.plist"];}
static BOOL ValidateRawSave(NSData *data,NSError **error){
  auto b=std::span<const uint8_t>((const uint8_t*)data.bytes,data.length);
  try{kartpad::ghost::Require(b.size()==kartpad::ghost::SaveBytes,"A save must be exactly 2867200 bytes.");kartpad::ghost::Require(kartpad::ghost::Read32(b,0)==0x524b5344&&kartpad::ghost::Read32(b,4)==0x30303036,"Unsupported save format.");kartpad::ghost::Require(kartpad::ghost::Read32(b,0x27ffc)==kartpad::ghost::Crc(b.first(0x27ffc)),"Save checksum mismatch.");return YES;}catch(const std::exception &e){if(error)*error=ManagerError(50,e.what());return NO;}
}
NSData *KartPadReadSave(NSString *profile,NSError **error){
  NSDictionary *location=SaveLocation(profile);if(!location){if(error)*error=ManagerError(51,"Unknown save profile.");return nil;}
  NSDictionary *attrs=[NSFileManager.defaultManager attributesOfItemAtPath:location[@"path"] error:error];if(!attrs)return nil;
  if([attrs fileSize]!=kartpad::ghost::SaveBytes){if(error)*error=ManagerError(52,"Unsupported save size.");return nil;}
  NSData *data=[NSData dataWithContentsOfFile:location[@"path"] options:0 error:error];return data&&ValidateRawSave(data,error)?data:nil;
}
BOOL KartPadHasPendingSaveRestore(void){return [NSFileManager.defaultManager fileExistsAtPath:RawSavePendingPath()];}
BOOL KartPadCancelSaveRestore(NSError **error){return !KartPadHasPendingSaveRestore()||[NSFileManager.defaultManager removeItemAtPath:RawSavePendingPath() error:error];}
static BOOL KartPadHasConflictingNonSavePendingChanges(void) {
  NSFileManager *files = NSFileManager.defaultManager;
  return KartPadHasPendingProfileTransferManifest() || KartPadHasPendingRetroGhost() ||
      [files fileExistsAtPath:PendingGhostPath()] ||
      [files fileExistsAtPath:PendingPath()] || [files fileExistsAtPath:PendingIdentityPath()] ||
      [files fileExistsAtPath:PendingLicensePath()];
}

static BOOL EnsureSupportRootExists(NSError **error) {
  return [NSFileManager.defaultManager createDirectoryAtPath:SupportRoot()
                                 withIntermediateDirectories:YES
                                                  attributes:nil
                                                       error:error];
}

BOOL KartPadStageSaveRestore(NSString *profile,NSData *data,NSError **error){
  if(KartPadHasConflictingNonSavePendingChanges()||KartPadHasPendingSaveRestore()||KartPadHasPendingRetroRating()){if(error)*error=ManagerError(53,"Apply or cancel the pending data change first.");return NO;}
  if(!SaveLocation(profile)||!ValidateRawSave(data,error))return NO;
  if(!EnsureSupportRootExists(error))return NO;
  NSData *request=[NSPropertyListSerialization dataWithPropertyList:@{@"profile":profile,@"data":data} format:NSPropertyListBinaryFormat_v1_0 options:0 error:error];
  return request&&[request writeToFile:RawSavePendingPath() options:NSDataWritingAtomic error:error];
}
static BOOL KartPadApplyPendingSaveRestore(NSError **error){
  if(!KartPadHasPendingSaveRestore())return YES;
  NSFileManager *files=NSFileManager.defaultManager;
  if([files fileExistsAtPath:PendingPath()]||[files fileExistsAtPath:PendingIdentityPath()]||[files fileExistsAtPath:PendingLicensePath()]||KartPadHasPendingGhost()){if(error)*error=ManagerError(54,"Conflicting pending data changes.");return NO;}
  NSDictionary *attrs=[files attributesOfItemAtPath:RawSavePendingPath() error:error];
  if(!attrs||[attrs fileSize]>kartpad::ghost::SaveBytes+4096){if(error && *error==nil)*error=ManagerError(54,"Invalid pending save restore request.");return NO;}
  NSData *request=[NSData dataWithContentsOfFile:RawSavePendingPath() options:0 error:error];
  if(request==nil){if(error && *error==nil)*error=ManagerError(54,"Pending save restore could not be read.");return NO;}
  NSDictionary *plist=[NSPropertyListSerialization propertyListWithData:request options:NSPropertyListImmutable format:nil error:error];
  if(![plist isKindOfClass:NSDictionary.class]||![plist[@"profile"] isKindOfClass:NSString.class]||![plist[@"data"] isKindOfClass:NSData.class]){if(error && *error==nil)*error=ManagerError(54,"Invalid pending save restore payload.");return NO;}
  NSDictionary *location=SaveLocation(plist[@"profile"]);
  if(!location){if(error && *error==nil)*error=ManagerError(51,"Unknown save profile.");return NO;}
  if(!ValidateRawSave(plist[@"data"],error))return NO;
  NSString *active=location[@"path"];
  if([files fileExistsAtPath:active]){
    // Back up raw bytes even if the live save is truncated or corrupt so a valid backup can still restore it.
    NSData *current=[NSData dataWithContentsOfFile:active options:0 error:nil];
    if((current==nil || ![current isEqual:plist[@"data"]]) && !BackupFile(active,@"SaveBackups",@"rksys-restore",NSUUID.UUID.UUIDString,error))return NO;
  }
  if(![files createDirectoryAtPath:active.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:error])return NO;
  if(![plist[@"data"] writeToFile:active options:NSDataWritingAtomic error:error])return NO;
  NSString *profile=plist[@"profile"];
  if(([profile isEqualToString:@"retro_rewind"]||[profile isEqualToString:@"retro_rewind_separate"])&&!KartPadHasPendingRetroFriend()){
    NSString *friendPath=[SupportRoot() stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRFriend/RRFriend.pul"];
    if([files fileExistsAtPath:friendPath]){
      if(!BackupFile(friendPath,@"SaveBackups",@"friends-cleared",NSUUID.UUID.UUIDString,error))return NO;
      if(![files removeItemAtPath:friendPath error:error])return NO;
    }
  }
  return KartPadCancelSaveRestore(error);
}

// Retro Rewind 6.14+ companion imports: RRRating.pul (v2 + legacy v1) and RRFriend.pul (#634).
namespace {
constexpr uint32_t kRatingMagic = 0x52525254u;
constexpr size_t kRatingCapacity = 100;
constexpr size_t kRatingHeader = 8;
constexpr size_t kRatingV2BaseBytes = kRatingHeader + kRatingCapacity * 12;
constexpr size_t kRatingV2PendingBytes = kRatingV2BaseBytes + 8;
constexpr size_t kRatingV1BaseBytes = kRatingHeader + kRatingCapacity * 16;
constexpr size_t kRatingV1TailBytes = kRatingV1BaseBytes + 32;
constexpr size_t kFriendListBytes = 4 * 0x3a20;
constexpr uint32_t kRatingMaxV2 = 1000000u;

struct RatingEntry { uint32_t pid; uint32_t vr; uint32_t br; };
struct RatingPending { bool present = false; uint32_t pid = 0; uint32_t penalizedVr = 0; };

uint32_t ReadBE32(const uint8_t *p) {
  return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
      (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}
uint16_t ReadBE16(const uint8_t *p) {
  return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | static_cast<uint16_t>(p[1]));
}
void WriteBE32(uint8_t *p, uint32_t v) {
  p[0] = static_cast<uint8_t>((v >> 24) & 0xffu);
  p[1] = static_cast<uint8_t>((v >> 16) & 0xffu);
  p[2] = static_cast<uint8_t>((v >> 8) & 0xffu);
  p[3] = static_cast<uint8_t>(v & 0xffu);
}
void WriteBE16(uint8_t *p, uint16_t v) {
  p[0] = static_cast<uint8_t>((v >> 8) & 0xffu);
  p[1] = static_cast<uint8_t>(v & 0xffu);
}
bool UsablePid(uint32_t pid) { return pid >= 1u && pid < 1000000000u; }

BOOL ParseRatingTable(NSData *data, std::vector<RatingEntry> &outEntries, RatingPending &outPending, NSError **error) {
  outEntries.clear();
  outPending = {};
  if (data.length < kRatingHeader) {
    if (error) *error = ManagerError(70, "Unsupported rating file length.");
    return NO;
  }
  const uint8_t *b = static_cast<const uint8_t *>(data.bytes);
  if (ReadBE32(b) != kRatingMagic || ReadBE16(b + 6) != kRatingCapacity) {
    if (error) *error = ManagerError(70, "Unsupported rating file format.");
    return NO;
  }
  const uint16_t version = ReadBE16(b + 4);
  NSMutableSet<NSNumber *> *seen = [NSMutableSet set];
  if (version == 2) {
    if (data.length != kRatingV2BaseBytes && data.length != kRatingV2PendingBytes) {
      if (error) *error = ManagerError(70, "Unsupported rating file length.");
      return NO;
    }
    for (size_t i = 0; i < kRatingCapacity; ++i) {
      const uint8_t *e = b + kRatingHeader + i * 12;
      const uint32_t pid = ReadBE32(e), vr = ReadBE32(e + 4), br = ReadBE32(e + 8);
      if (pid == 0) {
        if (vr != 0 || br != 0) { if (error) *error = ManagerError(70, "Invalid empty rating slot."); return NO; }
      } else {
        if (!UsablePid(pid) || [seen containsObject:@(pid)]) { if (error) *error = ManagerError(70, "Invalid or duplicate rating profile."); return NO; }
        [seen addObject:@(pid)];
        if (vr > kRatingMaxV2 || br > kRatingMaxV2) { if (error) *error = ManagerError(70, "Invalid rating value."); return NO; }
        outEntries.push_back({pid, vr, br});
      }
    }
    if (data.length == kRatingV2PendingBytes) {
      outPending.present = true;
      outPending.pid = ReadBE32(b + kRatingV2BaseBytes);
      outPending.penalizedVr = ReadBE32(b + kRatingV2BaseBytes + 4);
      if (!(outPending.pid == 0 && outPending.penalizedVr == 0)) {
        if (!UsablePid(outPending.pid) || outPending.penalizedVr > kRatingMaxV2) {
          if (error) *error = ManagerError(70, "Invalid pending race rating entry.");
          return NO;
        }
      }
    }
    return YES;
  }
  if (version == 1) {
    if (data.length != kRatingV1BaseBytes && data.length != kRatingV1TailBytes) {
      if (error) *error = ManagerError(70, "Unsupported rating file length.");
      return NO;
    }
    for (size_t i = 0; i < kRatingCapacity; ++i) {
      const uint8_t *e = b + kRatingHeader + i * 16;
      const uint32_t flags = ReadBE32(e + 12);
      if (flags != 0u && flags != 1u) { if (error) *error = ManagerError(70, "Unsupported rating entry flags."); return NO; }
      if (flags == 1u) {
        const uint32_t pid = ReadBE32(e);
        if (!UsablePid(pid) || [seen containsObject:@(pid)]) { if (error) *error = ManagerError(70, "Invalid or duplicate rating profile."); return NO; }
        [seen addObject:@(pid)];
        const uint32_t vrBits = ReadBE32(e + 4), brBits = ReadBE32(e + 8);
        float vrF = 0.0f, brF = 0.0f;
        std::memcpy(&vrF, &vrBits, sizeof(float));
        std::memcpy(&brF, &brBits, sizeof(float));
        if (!std::isfinite(vrF) || vrF < 0.0f || vrF > 10000.0f || !std::isfinite(brF) || brF < 0.0f || brF > 10000.0f) {
          if (error) *error = ManagerError(70, "Invalid rating value.");
          return NO;
        }
        const uint32_t vr = std::min<uint32_t>(kRatingMaxV2, static_cast<uint32_t>(static_cast<double>(vrF) * 100.0 + 0.5));
        const uint32_t br = std::min<uint32_t>(kRatingMaxV2, static_cast<uint32_t>(static_cast<double>(brF) * 100.0 + 0.5));
        outEntries.push_back({pid, vr, br});
      }
    }
    return YES;
  }
  if (error) *error = ManagerError(70, "Unsupported rating file format.");
  return NO;
}

NSArray<NSNumber *> * _Nullable ExtractSaveProfileIds(NSData *save, NSError **error) {
  if (!ValidateRawSave(save, error)) return nil;
  const uint8_t *b = static_cast<const uint8_t *>(save.bytes);
  NSMutableArray<NSNumber *> *ids = [NSMutableArray array];
  NSMutableSet<NSNumber *> *seen = [NSMutableSet set];
  for (size_t slot = 0; slot < 4; ++slot) {
    const size_t license = 8 + slot * 0x8cc0;
    if (ReadBE32(b + license) == 0x524b5044u) {
      const uint32_t pid = ReadBE32(b + license + 0x40 + 0x1c);
      if (pid != 0) {
        if (!UsablePid(pid) || [seen containsObject:@(pid)]) {
          if (error) *error = ManagerError(71, "The save has an unsupported or duplicate online profile.");
          return nil;
        }
        [seen addObject:@(pid)];
        [ids addObject:@(pid)];
      }
    }
  }
  if (ids.count == 0) {
    if (error) *error = ManagerError(71, "This save has no online profile to match ratings to.");
    return nil;
  }
  [ids sortUsingSelector:@selector(compare:)];
  return ids;
}

NSData * _Nullable MergeRatingTables(NSData *source, NSData * _Nullable destination, NSArray<NSNumber *> *selectedIds, NSError **error) {
  if (selectedIds.count == 0 || selectedIds.count > 4) {
    if (error) *error = ManagerError(72, "Select one to four valid save profiles.");
    return nil;
  }
  std::vector<RatingEntry> srcEntries, dstEntries;
  RatingPending srcPending, dstPending;
  if (!ParseRatingTable(source, srcEntries, srcPending, error)) return nil;
  if (destination != nil && !ParseRatingTable(destination, dstEntries, dstPending, error)) return nil;

  std::vector<RatingEntry> merged = dstEntries;
  NSMutableSet<NSNumber *> *matchedSet = [NSMutableSet set];
  for (NSNumber *num in selectedIds) {
    const uint32_t pid = num.unsignedIntValue;
    auto it = std::find_if(srcEntries.begin(), srcEntries.end(), [pid](const RatingEntry &e) { return e.pid == pid; });
    if (it == srcEntries.end()) {
      // Secondary offline licenses in rksys.dat may not have a Retro Rewind rating entry;
      // import all matching licenses rather than rejecting the whole file (#634).
      continue;
    }
    [matchedSet addObject:num];
    auto dstIt = std::find_if(merged.begin(), merged.end(), [pid](const RatingEntry &e) { return e.pid == pid; });
    if (dstIt != merged.end()) {
      *dstIt = *it;
    } else {
      merged.push_back(*it);
    }
  }
  if (matchedSet.count == 0) {
    if (error) *error = ManagerError(72, "None of the save's online profiles match a rating in RRRating.pul.");
    return nil;
  }
  if (merged.size() > kRatingCapacity) {
    if (error) *error = ManagerError(72, "The destination rating file is full.");
    return nil;
  }
  const size_t outSize = dstPending.present ? kRatingV2PendingBytes : kRatingV2BaseBytes;
  NSMutableData *out = [NSMutableData dataWithLength:outSize];
  uint8_t *dst = static_cast<uint8_t *>(out.mutableBytes);
  WriteBE32(dst, kRatingMagic);
  WriteBE16(dst + 4, 2);
  WriteBE16(dst + 6, kRatingCapacity);
  for (size_t i = 0; i < merged.size(); ++i) {
    uint8_t *e = dst + kRatingHeader + i * 12;
    WriteBE32(e, merged[i].pid);
    WriteBE32(e + 4, merged[i].vr);
    WriteBE32(e + 8, merged[i].br);
  }
  if (dstPending.present) {
    const bool cleared = dstPending.pid != 0 && [matchedSet containsObject:@(dstPending.pid)];
    WriteBE32(dst + kRatingV2BaseBytes, cleared ? 0u : dstPending.pid);
    WriteBE32(dst + kRatingV2BaseBytes + 4, cleared ? 0u : dstPending.penalizedVr);
  }
  return out;
}

NSString *RetroRatingLivePath() { return [SupportRoot() stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRRating/RRRating.pul"]; }
NSString *RetroRatingLegacyPath() { return [SupportRoot() stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RetroRewind6/RRRating.pul"]; }
NSString *RetroRatingPendingPath() { return [SupportRoot() stringByAppendingPathComponent:@"PendingRetroRating.plist"]; }
NSString *RetroFriendLivePath() { return [SupportRoot() stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRFriend/RRFriend.pul"]; }
NSString *RetroFriendPendingPath() { return [SupportRoot() stringByAppendingPathComponent:@"PendingRetroFriend.bin"]; }
}  // namespace

BOOL KartPadHasPendingRetroRating(void) { return [NSFileManager.defaultManager fileExistsAtPath:RetroRatingPendingPath()]; }
BOOL KartPadCancelPendingRetroRating(NSError **error) { return !KartPadHasPendingRetroRating() || [NSFileManager.defaultManager removeItemAtPath:RetroRatingPendingPath() error:error]; }

BOOL KartPadStageRetroRating(NSString *profile, NSData *data, NSError **error) {
  if (KartPadHasConflictingNonSavePendingChanges() || KartPadHasPendingRetroRating()) {
    if (error) *error = ManagerError(73, "Apply or cancel the pending data change first.");
    return NO;
  }
  if (![profile isEqualToString:@"retro_rewind"] && ![profile isEqualToString:@"retro_rewind_separate"]) {
    if (error) *error = ManagerError(73, "Rating restore requires a Retro Rewind save profile.");
    return NO;
  }
  NSData *save = nil;
  if (KartPadHasPendingSaveRestore()) {
    NSData *pendingRaw = [NSData dataWithContentsOfFile:RawSavePendingPath() options:0 error:nil];
    NSDictionary *pendingPlist = pendingRaw ? [NSPropertyListSerialization propertyListWithData:pendingRaw options:NSPropertyListImmutable format:nil error:nil] : nil;
    if ([pendingPlist isKindOfClass:NSDictionary.class] && [pendingPlist[@"profile"] isEqual:profile] && [pendingPlist[@"data"] isKindOfClass:NSData.class]) {
      save = pendingPlist[@"data"];
    }
  }
  if (!save) {
    save = KartPadReadSave(profile, error);
  }
  if (!save) return NO;
  NSArray<NSNumber *> *ids = ExtractSaveProfileIds(save, error);
  if (!ids) return NO;
  NSFileManager *files = NSFileManager.defaultManager;
  NSData *existing = nil;
  if ([files fileExistsAtPath:RetroRatingLivePath()]) {
    existing = [NSData dataWithContentsOfFile:RetroRatingLivePath() options:0 error:nil];
  } else if ([files fileExistsAtPath:RetroRatingLegacyPath()]) {
    existing = [NSData dataWithContentsOfFile:RetroRatingLegacyPath() options:0 error:nil];
  }
  NSError *mergeError = nil;
  if (!MergeRatingTables(data, existing, ids, &mergeError)) {
    // Only fall back to replacing existing when the live RRRating.pul itself fails validation
    // (corrupt/truncated). Never silently wipe a valid full 100-entry table.
    std::vector<RatingEntry> existingEntries;
    RatingPending existingPending;
    const bool existingCorrupt =
        existing != nil && !ParseRatingTable(existing, existingEntries, existingPending, nullptr);
    if (existingCorrupt && MergeRatingTables(data, nil, ids, error)) {
      mergeError = nil;
    } else {
      if (error && !*error) *error = mergeError;
      return NO;
    }
  }
  if (!EnsureSupportRootExists(error)) return NO;
  NSData *plist = [NSPropertyListSerialization dataWithPropertyList:@{@"profile" : profile, @"ids" : ids, @"source" : data}
                                                             format:NSPropertyListBinaryFormat_v1_0
                                                            options:0
                                                              error:error];
  return plist && [plist writeToFile:RetroRatingPendingPath() options:NSDataWritingAtomic error:error];
}

static BOOL KartPadApplyPendingRetroRating(NSError **error) {
  if (!KartPadHasPendingRetroRating()) return YES;
  NSFileManager *files = NSFileManager.defaultManager;
  NSDictionary *attrs = [files attributesOfItemAtPath:RetroRatingPendingPath() error:error];
  if (!attrs || [attrs fileSize] > 8192) { if (error) *error = ManagerError(74, "Invalid pending rating restore."); return NO; }
  NSData *raw = [NSData dataWithContentsOfFile:RetroRatingPendingPath() options:0 error:error];
  NSDictionary *plist = raw ? [NSPropertyListSerialization propertyListWithData:raw options:NSPropertyListImmutable format:nil error:error] : nil;
  if (![plist isKindOfClass:NSDictionary.class] || ![plist[@"profile"] isKindOfClass:NSString.class] ||
      ![plist[@"ids"] isKindOfClass:NSArray.class] || ![plist[@"source"] isKindOfClass:NSData.class]) {
    if (error) *error = ManagerError(74, "Invalid pending rating restore.");
    return NO;
  }
  NSData *save = KartPadReadSave(plist[@"profile"], error);
  if (!save) return NO;
  NSArray<NSNumber *> *ids = ExtractSaveProfileIds(save, error);
  if (!ids || ![ids isEqualToArray:plist[@"ids"]]) {
    if (error) *error = ManagerError(74, "The save's online profiles changed after staging.");
    return NO;
  }
  NSString *livePath = RetroRatingLivePath();
  NSString *existingPath = [files fileExistsAtPath:livePath] ? livePath : ([files fileExistsAtPath:RetroRatingLegacyPath()] ? RetroRatingLegacyPath() : nil);
  NSData *existing = existingPath ? [NSData dataWithContentsOfFile:existingPath options:0 error:nil] : nil;
  NSError *mergeError = nil;
  NSData *replacement = MergeRatingTables(plist[@"source"], existing, ids, &mergeError);
  if (!replacement && existing != nil) {
    // Only fall back when the existing live file is actually corrupt/truncated; preserve valid full tables.
    std::vector<RatingEntry> existingEntries;
    RatingPending existingPending;
    if (!ParseRatingTable(existing, existingEntries, existingPending, nullptr)) {
      replacement = MergeRatingTables(plist[@"source"], nil, ids, error);
    }
  }
  if (!replacement) {
    if (error && !*error) *error = mergeError;
    return NO;
  }
  if (existingPath && !BackupFile(existingPath, @"SaveBackups", @"ratings", NSUUID.UUID.UUIDString, error)) return NO;
  if (![files createDirectoryAtPath:livePath.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:error]) return NO;
  if (![replacement writeToFile:livePath options:NSDataWritingAtomic error:error]) return NO;
  return KartPadCancelPendingRetroRating(error);
}

BOOL KartPadHasPendingRetroFriend(void) { return [NSFileManager.defaultManager fileExistsAtPath:RetroFriendPendingPath()]; }
BOOL KartPadCancelPendingRetroFriend(NSError **error) { return !KartPadHasPendingRetroFriend() || [NSFileManager.defaultManager removeItemAtPath:RetroFriendPendingPath() error:error]; }

BOOL KartPadStageRetroFriend(NSData *data, NSError **error) {
  if (KartPadHasConflictingNonSavePendingChanges() || KartPadHasPendingRetroFriend()) {
    if (error) *error = ManagerError(75, "Apply or cancel the pending data change first.");
    return NO;
  }
  if (data.length != kFriendListBytes) {
    if (error) *error = ManagerError(75, "A Retro Rewind friend list (RRFriend.pul) must be exactly 59,520 bytes.");
    return NO;
  }
  if (!EnsureSupportRootExists(error)) return NO;
  return [data writeToFile:RetroFriendPendingPath() options:NSDataWritingAtomic error:error];
}

static BOOL KartPadApplyPendingRetroFriend(NSError **error) {
  if (!KartPadHasPendingRetroFriend()) return YES;
  NSFileManager *files = NSFileManager.defaultManager;
  NSDictionary *attrs = [files attributesOfItemAtPath:RetroFriendPendingPath() error:error];
  if (!attrs || [attrs fileSize] != kFriendListBytes) { if (error) *error = ManagerError(76, "Invalid pending friend-list restore."); return NO; }
  NSData *replacement = [NSData dataWithContentsOfFile:RetroFriendPendingPath() options:0 error:error];
  if (replacement.length != kFriendListBytes) { if (error && *error == nil) *error = ManagerError(76, "Invalid pending friend-list restore."); return NO; }
  NSString *livePath = RetroFriendLivePath();
  if ([files fileExistsAtPath:livePath] && !BackupFile(livePath, @"SaveBackups", @"friends", NSUUID.UUID.UUIDString, error)) return NO;
  if (![files createDirectoryAtPath:livePath.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:error]) return NO;
  if (![replacement writeToFile:livePath options:NSDataWritingAtomic error:error]) return NO;
  return KartPadCancelPendingRetroFriend(error);
}
