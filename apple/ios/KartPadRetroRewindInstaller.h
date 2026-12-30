#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef void (^KartPadRetroRewindInstallProgress)(NSString *status,
                                                   double fraction);

@interface KartPadRetroRewindInstaller : NSObject

+ (NSString *)requiredVersion;
// Exact version.txt value inside the pinned pack; normally requiredVersion.
+ (NSString *)requiredPackVersion;
+ (NSURL *)officialVersionManifestURL;
+ (NSURL *)officialArchiveURL;
+ (uint64_t)officialArchiveBytes;
+ (BOOL)requiresUpdateDownload;
+ (NSString *)installedRootPath;
+ (nullable NSString *)installedVersion;
+ (BOOL)isInstalled;
+ (BOOL)validateInstalledRoot:(NSString *)root error:(NSError **)error;
+ (BOOL)installArchiveAtURL:(NSURL *)archiveURL
                   progress:(nullable KartPadRetroRewindInstallProgress)progress
                      error:(NSError **)error;

// Player-added music (#441): .brstm files in RetroRewind6/MyStuff, which the
// pack's "My Stuff → RR Music" option lays over the game's music after a
// restart. Pack updates keep them.
+ (NSUInteger)customMusicCount;
// Adds one .brstm, or every .brstm inside a .zip, replacing same-named tracks.
+ (BOOL)importMusicFromURL:(NSURL *)url
                     added:(NSUInteger *)added
                   skipped:(NSUInteger *)skipped
                     error:(NSError **)error;
+ (NSUInteger)removeCustomMusic;

// Dolphin/WiiCompiled custom HD texture replacements (#618):
// .png/.dds files named tex1_<W>x<H>_<hash>[_<tlut>]_<format>.png/.dds
// (plus optional _mipN sidecars) in KartPad/texture_replacements/, toggled
// via [video] texture_replacements in Config.toml.
+ (NSString *)textureReplacementsPath;
+ (BOOL)textureReplacementsEnabled;
+ (BOOL)setTextureReplacementsEnabled:(BOOL)enabled error:(NSError **)error;
+ (NSUInteger)textureReplacementCount;
+ (NSString *)textureReplacementsMenuDetail;
+ (BOOL)isValidTextureReplacementFilename:(NSString *)filename
                               isSidecarMip:(nullable BOOL *)isSidecarMip;
+ (BOOL)importTextureReplacementsFromURL:(NSURL *)url
                                   added:(NSUInteger *)added
                                 skipped:(NSUInteger *)skipped
                                   error:(NSError **)error;
+ (NSUInteger)removeAllTextureReplacements;

// Full cross-device KartPad profile transfer (#234, #203):
// Exports/imports console identity (setting.txt), Mii database (RFL_DB.dat),
// Original & Retro saves (rksys.dat), Retro ratings (RRRating.pul), and
// country code as a validated ZIP compatible with Android KartPad.
+ (BOOL)hasPendingProfileTransfer;
+ (BOOL)cancelPendingProfileTransfer:(NSError **)error;
+ (nullable NSDictionary *)exportFullProfileToURL:(NSURL *)url
                                      countryCode:(nullable NSString *)countryCode
                                            error:(NSError **)error;
+ (nullable NSDictionary *)stageFullProfileImportFromURL:(NSURL *)url
                                   hasConflictingPending:(BOOL)hasConflicting
                                                   error:(NSError **)error;
+ (BOOL)applyPendingProfileTransferRestoredCountry:(NSString * _Nullable * _Nullable)restoredCountry
                                             error:(NSError **)error;

// Retro Rewind asset-override mods ("patches") (#617):
// Rejects executable code patches (Code.pul, Loader.pul, .dol, .rel, .gct or Riivolution <memory>),
// stores validated asset packs in KartPad/RetroRewindMods/, generates
// riivolution/kartpad-mods.xml, and mounts via [paths] overlay_roots when
// launching Retro Rewind.
+ (NSString *)retroRewindModsRootPath;
+ (NSDictionary *)retroRewindModsState;
+ (NSString *)retroRewindModsMenuDetail;
+ (BOOL)setRetroRewindModsEnabled:(BOOL)enabled error:(NSError **)error;
+ (BOOL)setRetroRewindModId:(NSString *)modId enabled:(BOOL)enabled error:(NSError **)error;
+ (BOOL)removeRetroRewindModId:(NSString *)modId error:(NSError **)error;
+ (NSUInteger)removeAllRetroRewindMods:(NSError **)error;
+ (nullable NSDictionary *)importRetroRewindModFromURL:(NSURL *)url error:(NSError **)error;
+ (BOOL)syncRetroRewindModsForRetroRewindSelected:(BOOL)retroRewind error:(NSError **)error;

// Renderer options & shader cache management for Speed & Graphics parity:
+ (BOOL)skipUnreadyPipelinesEnabled;
+ (BOOL)setSkipUnreadyPipelinesEnabled:(BOOL)enabled error:(NSError **)error;
+ (BOOL)disableCopyFilterEnabled;
+ (BOOL)setDisableCopyFilterEnabled:(BOOL)disabled error:(NSError **)error;
+ (NSDictionary *)shaderCacheStats;
+ (void)scheduleDriverShaderCacheClear;
+ (void)scheduleAllShaderCachesClear;
+ (nullable NSString *)pendingShaderCacheClearMode;
+ (NSUInteger)applyPendingShaderCacheClear;
+ (NSUInteger)clearDriverShaderCache;
+ (NSUInteger)clearAllShaderCaches;

@end

NS_ASSUME_NONNULL_END
