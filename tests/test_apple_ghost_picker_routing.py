"""Execute production picker callbacks with Foundation and small UIKit stand-ins."""
from pathlib import Path
import platform
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


@unittest.skipUnless(platform.system() == "Darwin", "Requires Apple Foundation")
class AppleGhostPickerRouting(unittest.TestCase):
    def test_import_picker_routing_and_mii_size_bounds(self):
        source = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        source = source[source.index("@implementation KartPadRuntimeOverlayHost {"):]
        methods = []
        for signature in (
            "- (void)cleanupPendingExportTempDir",
            "- (void)clearDocumentPickerFlags",
            "- (void)presentDocumentPicker:",
            "- (void)chooseSaveRestore:",
            "- (void)presentGhostPicker:(UIDocumentPickerViewController *)picker importing:",
            "- (void)presentGhostPicker:(UIDocumentPickerViewController *)picker\n",
            "- (void)documentPickerWasCancelled:",
            "- (void)documentPicker:(UIDocumentPickerViewController *)controller\n",
        ):
            start = source.index(signature)
            methods.append(source[start:source.index("\n}", start) + 2])
        program = r'''
#import <Foundation/Foundation.h>
#import <objc/runtime.h>
#include <cassert>
#include <initializer_list>
@class UIDocumentPickerViewController;
@protocol PickerDelegate
- (void)documentPicker:(UIDocumentPickerViewController *)picker didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls;
- (void)documentPickerWasCancelled:(UIDocumentPickerViewController *)picker;
@end
@protocol UIViewControllerTransitionCoordinatorContext <NSObject>
@end
@interface FakeTransitionCoordinator : NSObject
- (void)animateAlongsideTransition:(void (^)(id<UIViewControllerTransitionCoordinatorContext>))animation
                        completion:(void (^)(id<UIViewControllerTransitionCoordinatorContext>))completion;
@end
@implementation FakeTransitionCoordinator
- (void)animateAlongsideTransition:(void (^)(id<UIViewControllerTransitionCoordinatorContext>))animation
                        completion:(void (^)(id<UIViewControllerTransitionCoordinatorContext>))completion {
  (void)animation; if (completion) completion(nil);
}
@end
@interface UIViewController : NSObject
@property(nonatomic, readonly) BOOL isBeingDismissed;
@property(nonatomic, readonly) FakeTransitionCoordinator *transitionCoordinator;
- (void)presentViewController:(id)picker animated:(BOOL)animated completion:(id)completion;
- (void)dismissViewControllerAnimated:(BOOL)animated completion:(void (^)(void))completion;
@end
@interface UIAlertController : UIViewController
@end
@implementation UIAlertController
@end
@interface UIDocumentPickerViewController : NSObject
@property(nonatomic, weak) id<PickerDelegate> delegate;
- (instancetype)initForOpeningContentTypes:(NSArray *)types asCopy:(BOOL)copy;
@end
static UIDocumentPickerViewController *activePicker;
@implementation UIViewController
- (BOOL)isBeingDismissed { return NO; }
- (FakeTransitionCoordinator *)transitionCoordinator { return nil; }
- (void)presentViewController:(id)picker animated:(BOOL)animated completion:(id)completion {
  (void)animated; (void)completion; activePicker=picker;
}
- (void)dismissViewControllerAnimated:(BOOL)animated completion:(void (^)(void))completion {
  (void)animated; if (completion) completion();
}
@end
@implementation UIDocumentPickerViewController
- (instancetype)initForOpeningContentTypes:(NSArray *)types asCopy:(BOOL)copy {
  (void)types; (void)copy; return [super init];
}
@end
static UIViewController *presenter;
static UIViewController *KartPadVisibleViewController(id) { return presenter; }
static NSString *UTTypeData=@"data";
static unsigned saveCalls, retroCalls, originalCalls, musicCalls, textureCalls, retroModCalls, profileCalls, retroRatingCalls, retroFriendCalls, gameDataCalls;
static BOOL lastTextureDeleteCopies, lastRetroModDeleteCopies;
static unsigned miiCalls, documentReads;
static NSString *lastMessage;
@interface NSData (PickerReadProbe)
+ (instancetype)pickerProbeRead:(NSURL *)url options:(NSDataReadingOptions)options error:(NSError **)error;
@end
@implementation NSData (PickerReadProbe)
+ (instancetype)pickerProbeRead:(NSURL *)url options:(NSDataReadingOptions)options error:(NSError **)error {
  ++documentReads;
  return [self pickerProbeRead:url options:options error:error];
}
@end
static BOOL KartPadStageSaveRestore(NSString *, NSData *, NSError **) { ++saveCalls; return YES; }
static BOOL KartPadStageRetroRating(NSString *, NSData *, NSError **) { ++retroRatingCalls; return YES; }
static BOOL KartPadStageRetroFriend(NSData *, NSError **) { ++retroFriendCalls; return YES; }
[[maybe_unused]] static BOOL KartPadStageRetroGhost(NSData *, NSDictionary *, NSError **) { ++retroCalls; return YES; }
static BOOL KartPadStageOriginalGhost(NSData *, NSUInteger, NSError **) { ++originalCalls; return YES; }
static BOOL KartPadStageMiiImport(NSData *, NSString **, NSError **) { ++miiCalls; return YES; }
@interface KartPadRuntimeOverlayHost : NSObject <PickerDelegate> {
@public
  id _window;
  BOOL _choosingMusicImport, _choosingTextureImport, _choosingTextureFolderImport, _choosingProfileImport, _choosingRetroModImport, _choosingRetroModFolderImport, _choosingRetroFriendImport, _choosingGhostImport, _choosingMiiImport;
  NSString *_saveImportProfile;
  NSString *_retroRatingImportProfile;
  NSDictionary *_retroGhostSelection;
  NSUInteger _ghostLicense;
  NSURL *_pendingExportTempDir;
}
- (void)cleanupPendingExportTempDir;
- (void)clearDocumentPickerFlags;
- (void)presentDocumentPicker:(UIDocumentPickerViewController *)picker
                  prepareFlags:(void (^)(void))prepareFlags;
- (void)chooseSaveRestore:(NSString *)profile;
- (void)presentGhostPicker:(UIDocumentPickerViewController *)picker importing:(BOOL)importing;
- (void)presentGhostPicker:(UIDocumentPickerViewController *)picker
                 importing:(BOOL)importing
             exportTempDir:(NSURL *)exportTempDir;
- (void)showIntegrationAlert:(NSString *)title message:(NSString *)message;
- (void)importRetroMusicFromURLs:(NSArray<NSURL *> *)urls;
- (void)importTextureReplacementsFromURLs:(NSArray<NSURL *> *)urls deleteCopies:(BOOL)deleteCopies;
- (void)importRetroRewindModsFromURLs:(NSArray<NSURL *> *)urls deleteCopies:(BOOL)deleteCopies;
- (void)importProfileTransferFromURL:(NSURL *)url;
- (void)importExtractedGameDataFromURL:(NSURL *)url deleteAfterwards:(BOOL)remove;
@end
@implementation KartPadRuntimeOverlayHost
- (void)showIntegrationAlert:(NSString *)title message:(NSString *)message { (void)title; lastMessage=message; }
- (void)importRetroMusicFromURLs:(NSArray<NSURL *> *)urls { (void)urls; ++musicCalls; }
- (void)importTextureReplacementsFromURLs:(NSArray<NSURL *> *)urls deleteCopies:(BOOL)deleteCopies {
  (void)urls; ++textureCalls; lastTextureDeleteCopies = deleteCopies;
}
- (void)importRetroRewindModsFromURLs:(NSArray<NSURL *> *)urls deleteCopies:(BOOL)deleteCopies {
  (void)urls; ++retroModCalls; lastRetroModDeleteCopies = deleteCopies;
}
- (void)importProfileTransferFromURL:(NSURL *)url { (void)url; ++profileCalls; }
- (void)importExtractedGameDataFromURL:(NSURL *)url deleteAfterwards:(BOOL)remove {
  (void)url; (void)remove; ++gameDataCalls;
}
''' + "\n".join(methods) + "\n@end\nstatic constexpr bool HasRetroGhosts = " + str("KartPadStageRetroGhost" in source).lower() + r''';
static void ImportGhost(KartPadRuntimeOverlayHost *host, NSURL *url, BOOL retro) {
  assert([[NSMutableData dataWithLength:32] writeToURL:url atomically:YES]);
  host->_retroGhostSelection=retro ? @{@"track":@256} : nil;
  [host presentGhostPicker:[UIDocumentPickerViewController new] importing:YES];
  assert(activePicker.delegate==host);
  [activePicker.delegate documentPicker:activePicker didPickDocumentsAtURLs:@[url]];
  assert(retroCalls==unsigned(retro) && originalCalls==unsigned(!retro) && musicCalls==0 && gameDataCalls==0);
  assert(!host->_choosingGhostImport && host->_retroGhostSelection==nil);
}
int main(int argc, char **argv) { @autoreleasepool {
  assert(argc==2);
  method_exchangeImplementations(
      class_getClassMethod(NSData.class,@selector(dataWithContentsOfURL:options:error:)),
      class_getClassMethod(NSData.class,@selector(pickerProbeRead:options:error:)));
  presenter=[UIViewController new];
  NSURL *directory=[NSURL fileURLWithPath:@(argv[1])];
  NSURL *save=[directory URLByAppendingPathComponent:@"rksys.dat"];
  NSURL *ghost=[directory URLByAppendingPathComponent:@"ghost.rkg"];
  assert([[NSMutableData dataWithLength:0x2bc000] writeToURL:save atomically:YES]);
  for (BOOL retro : {NO, YES}) {
   if (retro && !HasRetroGhosts) continue;
   for (BOOL complete : {NO, YES}) {
    saveCalls=retroCalls=originalCalls=0;
    assert([[NSMutableData dataWithLength:0x2bc000] writeToURL:save atomically:YES]);
    KartPadRuntimeOverlayHost *host=[KartPadRuntimeOverlayHost new];
    [host chooseSaveRestore:@"original"];
    assert(activePicker.delegate==host);
    if (complete) [activePicker.delegate documentPicker:activePicker didPickDocumentsAtURLs:@[save]];
    else [activePicker.delegate documentPickerWasCancelled:activePicker];
    assert(saveCalls==unsigned(complete) && host->_saveImportProfile==nil);
    ImportGhost(host,ghost,retro);
    assert(saveCalls==unsigned(complete));
  }
  saveCalls=retroCalls=originalCalls=0;
  KartPadRuntimeOverlayHost *host=[KartPadRuntimeOverlayHost new];
  host->_choosingMusicImport=YES;
  if (HasRetroGhosts) host->_retroGhostSelection=@{@"track":@256};
  UIDocumentPickerViewController *music=[UIDocumentPickerViewController new];
  music.delegate=host;
  [music.delegate documentPickerWasCancelled:music];
  assert(!host->_choosingMusicImport && host->_retroGhostSelection==nil);
  ImportGhost(host,ghost,retro);
  [host presentGhostPicker:[UIDocumentPickerViewController new] importing:NO];
  assert(activePicker.delegate==nil); // Export completion must not enter an import callback.
  }
  // Manager format validation is separate; the picker must not read wrong-sized files.
  for (NSUInteger length : {1024u*1024u,0u,73u,74u,75u}) {
    NSURL *mii=[directory URLByAppendingPathComponent:[NSString stringWithFormat:@"selected-%lu.mii",(unsigned long)length]];
    assert([[NSMutableData dataWithLength:length] writeToURL:mii atomically:YES]);
    KartPadRuntimeOverlayHost *host=[KartPadRuntimeOverlayHost new];
    host->_choosingMiiImport=YES;
    documentReads=miiCalls=0;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[mii]];
    assert(!host->_choosingMiiImport);
    assert(documentReads==unsigned(length==74) && miiCalls==unsigned(length==74));
    if (length!=74) assert([lastMessage containsString:@"74"]);
    assert(![NSFileManager.defaultManager fileExistsAtPath:mii.path]);
  }
  // HD Texture picker routing: file/zip deletes copied temp, folder keeps original, cancel clears both flags.
  {
    KartPadRuntimeOverlayHost *host = [KartPadRuntimeOverlayHost new];
    textureCalls = gameDataCalls = 0;
    host->_choosingTextureImport = YES;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[save]];
    assert(textureCalls == 1 && lastTextureDeleteCopies == YES && !host->_choosingTextureImport && gameDataCalls == 0);
    host->_choosingTextureFolderImport = YES;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[directory]];
    assert(textureCalls == 2 && lastTextureDeleteCopies == NO && !host->_choosingTextureFolderImport && gameDataCalls == 0);
    host->_choosingTextureImport = YES;
    host->_choosingTextureFolderImport = YES;
    [host documentPickerWasCancelled:[UIDocumentPickerViewController new]];
    assert(!host->_choosingTextureImport && !host->_choosingTextureFolderImport);
  }
  // Retro Rewind Mods and Full Profile Transfer picker routing and cancel cleanup.
  {
    KartPadRuntimeOverlayHost *host = [KartPadRuntimeOverlayHost new];
    retroModCalls = profileCalls = gameDataCalls = 0;
    host->_choosingRetroModImport = YES;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[save]];
    assert(retroModCalls == 1 && lastRetroModDeleteCopies == YES && !host->_choosingRetroModImport && gameDataCalls == 0);
    host->_choosingRetroModFolderImport = YES;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[directory]];
    assert(retroModCalls == 2 && lastRetroModDeleteCopies == NO && !host->_choosingRetroModFolderImport && gameDataCalls == 0);
    host->_choosingProfileImport = YES;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[save]];
    assert(profileCalls == 1 && !host->_choosingProfileImport && gameDataCalls == 0);
    host->_choosingRetroModImport = YES;
    host->_choosingRetroModFolderImport = YES;
    host->_choosingProfileImport = YES;
    host->_choosingRetroFriendImport = YES;
    host->_retroRatingImportProfile = @"retro_rewind";
    [host documentPickerWasCancelled:[UIDocumentPickerViewController new]];
    assert(!host->_choosingRetroModImport && !host->_choosingRetroModFolderImport && !host->_choosingProfileImport && !host->_choosingRetroFriendImport && host->_retroRatingImportProfile == nil);
    // Retro Rewind 6.14 rating and friend-list companion pickers (#634).
    NSURL *ratingUrl = [directory URLByAppendingPathComponent:@"RRRating.pul"];
    NSURL *friendUrl = [directory URLByAppendingPathComponent:@"RRFriend.pul"];
    assert([[NSMutableData dataWithLength:1216] writeToURL:ratingUrl atomically:YES]);
    assert([[NSMutableData dataWithLength:59520] writeToURL:friendUrl atomically:YES]);
    retroRatingCalls = retroFriendCalls = 0;
    host->_retroRatingImportProfile = @"retro_rewind";
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[ratingUrl]];
    assert(retroRatingCalls == 1 && host->_retroRatingImportProfile == nil && gameDataCalls == 0);
    host->_choosingRetroFriendImport = YES;
    [host documentPicker:[UIDocumentPickerViewController new] didPickDocumentsAtURLs:@[friendUrl]];
    assert(retroFriendCalls == 1 && !host->_choosingRetroFriendImport && gameDataCalls == 0);
    // Export temp directory must be removed when the export picker completes or cancels.
    NSURL *exportDir = [directory URLByAppendingPathComponent:@"KartPadExport-test" isDirectory:YES];
    assert([NSFileManager.defaultManager createDirectoryAtURL:exportDir withIntermediateDirectories:YES attributes:nil error:nil]);
    [host presentGhostPicker:[UIDocumentPickerViewController new] importing:NO exportTempDir:exportDir];
    assert(activePicker.delegate == host);
    [host documentPickerWasCancelled:activePicker];
    assert(host->_pendingExportTempDir == nil);
    assert(![NSFileManager.defaultManager fileExistsAtPath:exportDir.path]);
  }
} }
'''
        with tempfile.TemporaryDirectory(prefix="kartpad-apple-picker-") as temporary:
            probe = Path(temporary) / "picker.mm"
            executable = Path(temporary) / "picker"
            probe.write_text(program)
            build = subprocess.run([
                "clang++", "-std=c++20", "-fobjc-arc", "-Wall", "-Wextra", "-Werror",
                "-framework", "Foundation", str(probe), "-o", str(executable),
            ], capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stderr)
            run = subprocess.run([str(executable), temporary], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stderr)


if __name__ == "__main__":
    unittest.main()
