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

@end

NS_ASSUME_NONNULL_END
