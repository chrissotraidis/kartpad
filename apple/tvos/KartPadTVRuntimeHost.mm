#import "../mobile/KartPadPrivateServerSettings.h"
#import "kartpad_mobile_runtime_host.h"

#import "KartPadClassicInput.h"
#import "KartPadPhysicalControllers.h"
#import "KartPadRetroRewindInstaller.h"
#import "SunPadDiagnostics.h"
#import "SunPadSettings.h"
#include "../mobile/KartPadDsuController.inc.mm"

#import <CommonCrypto/CommonDigest.h>
#import <GameController/GameController.h>
#import <UIKit/UIKit.h>

#include <algorithm>
#include <cstring>

namespace {

NSString *const kKartPadTVProfileKey = @"KartPadTVRuntimeProfile";
NSString *const kKartPadSupportedDOLHash =
    @"80d18895b39c63bd80f457398bfcbb91b7d16ac116a41a88967e954080155b05";
NSString *const kKartPadSupportedRELHash =
    @"16d9d146112541fefea701ecb5bc1a496f9d50e4a752fbb5b6778e7c6399f67d";

BOOL gKartPadTVRuntimeActive = NO;
BOOL gKartPadTVRetroRewindSelected = NO;

NSString *KartPadTVCacheRoot() {
  return [[NSSearchPathForDirectoriesInDomains(
      NSCachesDirectory, NSUserDomainMask, YES) firstObject]
      stringByAppendingPathComponent:@"KartPad"];
}

NSString *KartPadTVSupportRoot() {
  // tvOS permits only purgeable local files outside its small preferences
  // allowance. Keep all filesystem-backed runtime state in Library/Caches.
  return KartPadTVCacheRoot();
}

NSString *KartPadTVGameDataRoot() {
  return [KartPadTVCacheRoot() stringByAppendingPathComponent:@"GameData"];
}

NSString *KartPadTVSHA256(NSString *path, NSError **error) {
  NSInputStream *stream = [NSInputStream inputStreamWithFileAtPath:path];
  if (stream == nil) return nil;
  [stream open];
  CC_SHA256_CTX context;
  CC_SHA256_Init(&context);
  NSMutableData *storage = [NSMutableData dataWithLength:1024 * 1024];
  while (true) {
    NSInteger count = [stream read:static_cast<uint8_t *>(storage.mutableBytes)
                         maxLength:storage.length];
    if (count < 0) {
      if (error != nullptr) *error = stream.streamError;
      [stream close];
      return nil;
    }
    if (count == 0) break;
    CC_SHA256_Update(&context, storage.bytes, static_cast<CC_LONG>(count));
  }
  [stream close];
  unsigned char digest[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256_Final(digest, &context);
  NSMutableString *result =
      [NSMutableString stringWithCapacity:CC_SHA256_DIGEST_LENGTH * 2];
  for (NSUInteger index = 0; index < CC_SHA256_DIGEST_LENGTH; ++index) {
    [result appendFormat:@"%02x", digest[index]];
  }
  return result;
}

NSString *KartPadTVValidateGameData(NSError **error) {
  NSString *root = KartPadTVGameDataRoot();
  NSArray<NSString *> *required = @[
    @"sys/boot.bin", @"sys/bi2.bin", @"sys/apploader.img", @"sys/fst.bin",
    @"sys/main.dol", @"files/rel/StaticR.rel",
  ];
  for (NSString *relative in required) {
    if (![NSFileManager.defaultManager
            fileExistsAtPath:[root stringByAppendingPathComponent:relative]]) {
      return [NSString stringWithFormat:@"Missing %@.", relative];
    }
  }
  NSData *boot = [NSData dataWithContentsOfFile:
      [root stringByAppendingPathComponent:@"sys/boot.bin"]
                                           options:0 error:error];
  if (boot.length < 0x20) return @"sys/boot.bin is missing or truncated.";
  const uint8_t *bytes = static_cast<const uint8_t *>(boot.bytes);
  if (std::memcmp(bytes, "RMCP01", 6) != 0 || bytes[6] != 0 || bytes[7] != 0) {
    return @"KartPad supports RMCP01 (PAL), disc 0, revision 0 only.";
  }
  const uint32_t magic = (static_cast<uint32_t>(bytes[0x18]) << 24) |
                         (static_cast<uint32_t>(bytes[0x19]) << 16) |
                         (static_cast<uint32_t>(bytes[0x1a]) << 8) |
                         static_cast<uint32_t>(bytes[0x1b]);
  if (magic != 0x5d1c9ea3u) return @"The Wii disc header is invalid.";
  NSString *hash = KartPadTVSHA256(
      [root stringByAppendingPathComponent:@"sys/main.dol"], error);
  if (hash == nil) {
    return @"Could not read sys/main.dol from the game data folder.";
  }
  if (![hash isEqualToString:kKartPadSupportedDOLHash]) {
    return @"This game data is modified (for example Wiimmfi-patched or pre-patched). Please use a clean RMCP01 dump.";
  }
  NSString *relHash = KartPadTVSHA256(
      [root stringByAppendingPathComponent:@"files/rel/StaticR.rel"], error);
  if (relHash == nil) {
    return @"Could not read files/rel/StaticR.rel from the game data folder.";
  }
  if (![relHash isEqualToString:kKartPadSupportedRELHash]) {
    return @"This game data is modified (for example Wiimmfi-patched or pre-patched). Please use a clean RMCP01 dump.";
  }
  return nil;
}

NSString *KartPadTVEscapedTOMLPath(NSString *path) {
  return [[path stringByReplacingOccurrencesOfString:@"\\" withString:@"\\\\"]
      stringByReplacingOccurrencesOfString:@"\"" withString:@"\\\""];
}

BOOL KartPadTVWriteRuntimePaths(NSError **error) {
  NSFileManager *files = NSFileManager.defaultManager;
  NSString *support = KartPadTVSupportRoot();
  NSString *cache = KartPadTVCacheRoot();
  NSString *logs = [support stringByAppendingPathComponent:@"Logs"];
  if (![files createDirectoryAtPath:support withIntermediateDirectories:YES
                         attributes:nil error:error] ||
      ![files createDirectoryAtPath:cache withIntermediateDirectories:YES
                         attributes:nil error:error] ||
      ![files createDirectoryAtPath:logs withIntermediateDirectories:YES
                         attributes:nil error:error]) {
    return NO;
  }
  NSString *configPath = [support stringByAppendingPathComponent:@"Config.toml"];
  NSString *config = [NSString stringWithContentsOfFile:configPath
                                                encoding:NSUTF8StringEncoding
                                                   error:nil] ?: @"";
  NSArray<NSString *> *keys = @[@"dvd_root", @"retro_rewind_root"];
  for (NSString *key in keys) {
    NSString *pattern = [NSString stringWithFormat:@"(?m)^\\s*#?\\s*%@\\s*=.*(?:\\n|$)",
        [NSRegularExpression escapedPatternForString:key]];
    NSRegularExpression *expression =
        [NSRegularExpression regularExpressionWithPattern:pattern options:0
                                                     error:error];
    if (expression == nil) return NO;
    config = [expression stringByReplacingMatchesInString:config options:0
        range:NSMakeRange(0, config.length) withTemplate:@""];
  }
  NSString *paths = [NSString stringWithFormat:
      @"\n[paths]\ndvd_root = \"%@\"\nretro_rewind_root = \"%@\"\n",
      KartPadTVEscapedTOMLPath(KartPadTVGameDataRoot()),
      KartPadTVEscapedTOMLPath(KartPadRetroRewindInstaller.installedRootPath)];
  NSRegularExpression *existingPaths = [NSRegularExpression
      regularExpressionWithPattern:@"(?m)^\\s*\\[paths\\]\\s*$" options:0
                           error:error];
  if (existingPaths == nil) return NO;
  NSTextCheckingResult *match = [existingPaths firstMatchInString:config options:0
      range:NSMakeRange(0, config.length)];
  if (match != nil) {
    NSString *entries = [paths stringByReplacingOccurrencesOfString:@"\n[paths]" withString:@""];
    config = [config stringByReplacingCharactersInRange:
        NSMakeRange(NSMaxRange(match.range), 0) withString:entries];
  } else {
    config = [config stringByAppendingString:paths];
  }
  NSError *atomicError = nil;
  if ([config writeToFile:configPath atomically:YES
                 encoding:NSUTF8StringEncoding error:&atomicError]) {
    return YES;
  }
  NSError *directError = nil;
  if ([config writeToFile:configPath atomically:NO
                 encoding:NSUTF8StringEncoding error:&directError]) {
    return YES;
  }
  if (error != nullptr) *error = directError ?: atomicError;
  return NO;
}

BOOL KartPadTVHasExtendedController() {
  for (GCController *controller in GCController.controllers) {
    if (controller.extendedGamepad != nil) return YES;
  }
  return [KartPadDsuController sharedController].isConnected;
}

UIButton *KartPadTVButton(NSString *title, UIColor *color,
                          void (^handler)(void)) {
  UIButtonConfiguration *configuration =
      [UIButtonConfiguration filledButtonConfiguration];
  configuration.title = title;
  configuration.baseBackgroundColor = color;
  configuration.baseForegroundColor = UIColor.whiteColor;
  configuration.cornerStyle = UIButtonConfigurationCornerStyleLarge;
  configuration.contentInsets = NSDirectionalEdgeInsetsMake(22, 34, 22, 34);
  UIButton *button = [UIButton buttonWithConfiguration:configuration
      primaryAction:[UIAction actionWithHandler:^(__kindof UIAction *action) {
    (void)action;
    if (handler != nil) handler();
  }]];
  return button;
}

}  // namespace

@interface KartPadTVSetupViewController : UIViewController
@property(nonatomic, strong) UILabel *statusLabel;
@property(nonatomic, strong) UIStackView *actions;
@property(nonatomic, strong) CAGradientLayer *gradient;
- (void)showStatus:(NSString *)status buttons:(NSArray<UIButton *> *)buttons;
@end

@implementation KartPadTVSetupViewController

- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.blackColor;
  CAGradientLayer *gradient = CAGradientLayer.layer;
  gradient.colors = @[
    (__bridge id)[UIColor colorWithRed:0.02 green:0.06 blue:0.14 alpha:1].CGColor,
    (__bridge id)[UIColor colorWithRed:0.12 green:0.04 blue:0.18 alpha:1].CGColor,
  ];
  gradient.startPoint = CGPointMake(0, 0);
  gradient.endPoint = CGPointMake(1, 1);
  [self.view.layer insertSublayer:gradient atIndex:0];
  self.gradient = gradient;

  UILabel *title = [[UILabel alloc] init];
  title.text = @"KartPad for Apple TV";
  title.font = [UIFont systemFontOfSize:54 weight:UIFontWeightBold];
  title.textColor = UIColor.whiteColor;
  title.textAlignment = NSTextAlignmentCenter;

  UILabel *status = [[UILabel alloc] init];
  status.font = [UIFont systemFontOfSize:28 weight:UIFontWeightRegular];
  status.textColor = [UIColor colorWithWhite:1 alpha:0.78];
  status.textAlignment = NSTextAlignmentCenter;
  status.numberOfLines = 0;
  self.statusLabel = status;

  UIStackView *actions = [[UIStackView alloc] init];
  actions.axis = UILayoutConstraintAxisHorizontal;
  actions.alignment = UIStackViewAlignmentCenter;
  actions.distribution = UIStackViewDistributionFillEqually;
  actions.spacing = 30;
  self.actions = actions;

  UIStackView *content = [[UIStackView alloc]
      initWithArrangedSubviews:@[title, status, actions]];
  content.translatesAutoresizingMaskIntoConstraints = NO;
  content.axis = UILayoutConstraintAxisVertical;
  content.spacing = 34;
  [self.view addSubview:content];
  [NSLayoutConstraint activateConstraints:@[
    [content.centerXAnchor constraintEqualToAnchor:self.view.centerXAnchor],
    [content.centerYAnchor constraintEqualToAnchor:self.view.centerYAnchor],
    [content.widthAnchor constraintLessThanOrEqualToAnchor:self.view.widthAnchor
                                                multiplier:0.78],
    [content.widthAnchor constraintGreaterThanOrEqualToConstant:720],
  ]];
}

- (void)viewDidLayoutSubviews {
  [super viewDidLayoutSubviews];
  self.gradient.frame = self.view.bounds;
}

- (void)showStatus:(NSString *)status buttons:(NSArray<UIButton *> *)buttons {
  self.statusLabel.text = status;
  for (UIView *view in self.actions.arrangedSubviews) {
    [self.actions removeArrangedSubview:view];
    [view removeFromSuperview];
  }
  for (UIButton *button in buttons) [self.actions addArrangedSubview:button];
  [self setNeedsFocusUpdate];
  [self updateFocusIfNeeded];
}

@end

@interface KartPadTVLaunchHost : NSObject
@property(nonatomic, strong) UIWindow *window;
@property(nonatomic, strong) KartPadTVSetupViewController *root;
@property(nonatomic, strong) NSURLSessionDownloadTask *downloadTask;
@property(nonatomic, assign) BOOL finished;
@property(nonatomic, assign) BOOL succeeded;
- (BOOL)run;
- (void)showGameDataState;
- (void)selectRetroRewind:(BOOL)retroRewind;
- (void)finishWithRetroRewind:(BOOL)retroRewind;
- (void)showControllerRequired:(BOOL)retroRewind;
- (void)downloadRetroRewind;
- (void)installArchiveAtPath:(NSString *)archivePath;
- (UIWindowScene *)availableScene;
- (void)showFailure:(NSString *)title error:(NSError *)error
              retry:(void (^)(void))retry;
@end

@implementation KartPadTVLaunchHost

- (UIWindowScene *)availableScene {
  for (UIScene *scene in UIApplication.sharedApplication.connectedScenes) {
    if ([scene isKindOfClass:UIWindowScene.class] &&
        scene.activationState != UISceneActivationStateUnattached) {
      return (UIWindowScene *)scene;
    }
  }
  return nil;
}

- (void)showGameDataState {
  NSError *error = nil;
  NSString *problem = KartPadTVValidateGameData(&error);
  if (problem != nil || error != nil) {
    NSString *detail = problem ?: error.localizedDescription;
    NSString *message = [NSString stringWithFormat:
        @"Game data is not included. Stage your own validated RMCP01 DATA folder from a Mac, then choose Retry.\n\n%@",
        detail];
    __weak KartPadTVLaunchHost *weakSelf = self;
    UIButton *retry = KartPadTVButton(@"Retry", UIColor.systemBlueColor, ^{
      [weakSelf showGameDataState];
    });
    [self.root showStatus:message buttons:@[retry]];
    return;
  }
  __weak KartPadTVLaunchHost *weakSelf = self;
  UIButton *original = KartPadTVButton(@"Mario Kart Wii", UIColor.systemBlueColor, ^{
    [weakSelf selectRetroRewind:NO];
  });
  UIButton *retro = KartPadTVButton(@"Retro Rewind", UIColor.systemPinkColor, ^{
    [weakSelf selectRetroRewind:YES];
  });
  UIButton *multiplayer = KartPadTVButton(@"Multiplayer…", UIColor.systemGrayColor, ^{
    [weakSelf showMultiplayer];
  });
  UIButton *dsu = KartPadTVButton(@"DSU Motion…", UIColor.systemIndigoColor, ^{
    [weakSelf showDsuSettings];
  });
  NSString *dsuNote = [KartPadDsuController sharedController].enabled
      ? [NSString stringWithFormat:@"\nDSU Motion Controller: %@",
         [[KartPadDsuController sharedController] statusSummary]]
      : @"";
  [self.root showStatus:[NSString stringWithFormat:
      @"Choose a mode. An Extended Gamepad or connected DSU phone controller is required for gameplay.%@",
      dsuNote]
                    buttons:@[original, retro, multiplayer, dsu]];
}

- (void)showDsuSettings {
  KartPadDsuController *dsu = [KartPadDsuController sharedController];
  UIAlertController *sheet = [UIAlertController alertControllerWithTitle:@"DSU Motion Controller (Experimental)"
      message:[NSString stringWithFormat:
          @"Status: %@\n\nConnect a Cemuhook / DSU phone app (such as MotionSource or DSUController) on the same Wi-Fi network to steer Player 1 by tilting your phone.",
          [dsu statusSummary]]
      preferredStyle:UIAlertControllerStyleAlert];
  __weak KartPadTVLaunchHost *weakSelf = self;
  [sheet addAction:[UIAlertAction actionWithTitle:dsu.enabled ? @"Turn Off DSU Controller" : @"Turn On DSU Controller"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    dsu.enabled = !dsu.enabled;
    if (dsu.enabled) [dsu start];
    [weakSelf showGameDataState];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:@"Server Address & Port…"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    [weakSelf showDsuEndpointEditor];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:[NSString stringWithFormat:@"Slot: %ld (Cycle 0–3)", (long)dsu.padSlot]
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    dsu.padSlot = (dsu.padSlot + 1) % 4;
    [weakSelf showDsuSettings];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:dsu.inverted ? @"Invert Tilt: On" : @"Invert Tilt: Off"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    dsu.inverted = !dsu.inverted;
    [weakSelf showDsuSettings];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:[NSString stringWithFormat:@"Tilt Sensitivity: %.2gx", dsu.sensitivity]
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    const float steps[] = {0.75f, 1.0f, 1.5f, 2.0f};
    float next = steps[0];
    for (size_t i = 0; i < 4; ++i) {
      if (dsu.sensitivity < steps[i] - 0.05f) {
        next = steps[i];
        break;
      }
    }
    dsu.sensitivity = next;
    [weakSelf showDsuSettings];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:@"Recenter Tilt"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    [dsu recenter];
    [weakSelf showGameDataState];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:@"Back" style:UIAlertActionStyleCancel handler:nil]];
  [self presentMultiplayerAlert:sheet];
}

static BOOL KartPadTVIsValidDsuHost(NSString *host) {
  if (host.length == 0 || host.length > 253) return NO;
  if ([host containsString:@"://"] ||
      [host rangeOfCharacterFromSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].location != NSNotFound ||
      [host rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound) {
    return NO;
  }
  for (NSUInteger i = 0; i < host.length; ++i) {
    unichar c = [host characterAtIndex:i];
    BOOL allowed = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                   (c >= '0' && c <= '9') || c == '.' || c == '-';
    if (!allowed) return NO;
  }
  if ([host hasPrefix:@"."] || [host hasSuffix:@"."] ||
      [host hasPrefix:@"-"] || [host hasSuffix:@"-"]) {
    return NO;
  }
  return YES;
}

static BOOL KartPadTVParseDsuPort(NSString *rawPort, NSInteger *outPort) {
  NSString *trimmed = [rawPort stringByTrimmingCharactersInSet:
      NSCharacterSet.whitespaceAndNewlineCharacterSet];
  if (trimmed.length == 0) {
    if (outPort != nullptr) *outPort = 26760;
    return YES;
  }
  if (trimmed.length > 5) return NO;
  NSInteger parsed = 0;
  for (NSUInteger i = 0; i < trimmed.length; ++i) {
    unichar c = [trimmed characterAtIndex:i];
    if (c < '0' || c > '9') return NO;
    parsed = parsed * 10 + (NSInteger)(c - '0');
  }
  if (parsed < 1 || parsed > 65535) return NO;
  if (outPort != nullptr) *outPort = parsed;
  return YES;
}

- (void)showDsuEndpointEditor {
  KartPadDsuController *dsu = [KartPadDsuController sharedController];
  UIAlertController *editor = [UIAlertController alertControllerWithTitle:@"DSU Server Address"
      message:@"Enter the IPv4 address and UDP port shown by your phone's DSU / Cemuhook app (default port 26760)."
      preferredStyle:UIAlertControllerStyleAlert];
  [editor addTextFieldWithConfigurationHandler:^(UITextField *field) {
    field.text = dsu.serverHost;
    field.placeholder = @"192.168.1.50";
    field.autocapitalizationType = UITextAutocapitalizationTypeNone;
    field.autocorrectionType = UITextAutocorrectionTypeNo;
  }];
  [editor addTextFieldWithConfigurationHandler:^(UITextField *field) {
    field.text = [NSString stringWithFormat:@"%ld", (long)dsu.serverPort];
    field.placeholder = @"26760";
    field.keyboardType = UIKeyboardTypeNumberPad;
  }];
  __weak KartPadTVLaunchHost *weakSelf = self;
  __weak UIAlertController *weakEditor = editor;
  [editor addAction:[UIAlertAction actionWithTitle:@"Save"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    (void)action;
    UIAlertController *strongEditor = weakEditor;
    NSString *rawHost = strongEditor.textFields.count > 0 ? (strongEditor.textFields[0].text ?: @"") : @"";
    NSString *host = [rawHost stringByTrimmingCharactersInSet:
        NSCharacterSet.whitespaceAndNewlineCharacterSet];
    NSString *rawPort = strongEditor.textFields.count > 1 ? (strongEditor.textFields[1].text ?: @"") : @"";
    NSInteger port = 26760;
    if (!KartPadTVIsValidDsuHost(host)) {
      [weakSelf showFailure:@"Enter a valid IPv4 address or hostname without spaces, a URL scheme, or a port."
                      error:nil retry:^{ [weakSelf showDsuEndpointEditor]; }];
      return;
    }
    if (!KartPadTVParseDsuPort(rawPort, &port)) {
      [weakSelf showFailure:@"Enter a UDP port number between 1 and 65535 (default 26760)."
                      error:nil retry:^{ [weakSelf showDsuEndpointEditor]; }];
      return;
    }
    dsu.serverHost = host;
    dsu.serverPort = port;
    dsu.enabled = YES;
    [dsu start];
    [weakSelf showGameDataState];
  }]];
  [editor addAction:[UIAlertAction actionWithTitle:@"Cancel" style:UIAlertActionStyleCancel handler:nil]];
  [self presentMultiplayerAlert:editor];
}

- (void)presentMultiplayerAlert:(UIAlertController *)alert {
  dispatch_async(dispatch_get_main_queue(), ^{
    UIViewController *presented = self.root.presentedViewController;
    void (^present)(void) = ^{
      dispatch_async(dispatch_get_main_queue(), ^{
        [self.root presentViewController:alert animated:YES completion:nil];
      });
    };
    if ([presented isKindOfClass:UIAlertController.class]) {
      if (presented.isBeingDismissed && presented.transitionCoordinator) {
        [presented.transitionCoordinator animateAlongsideTransition:nil
            completion:^(id<UIViewControllerTransitionCoordinatorContext> context) { present(); }];
      } else {
        [presented dismissViewControllerAnimated:YES completion:present];
      }
    } else {
      present();
    }
  });
}

- (void)showMultiplayer {
  UIAlertController *sheet = [UIAlertController alertControllerWithTitle:@"Multiplayer"
      message:@"Both games support local split-screen. Register each connected Extended Gamepad with A in the game. DualShock 4 and DualSense use Cross for A by default.\n\nPrivate friend rooms use Nintendo WFC → Friends. Everyone needs the same game, version and server. Original Mario Kart Wii needs a compatible private server. MeleePad room codes and chat are not available."
      preferredStyle:UIAlertControllerStyleAlert];
  __weak KartPadTVLaunchHost *weakSelf = self;
  [sheet addAction:[UIAlertAction actionWithTitle:@"Private Wii Server…"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    [weakSelf showPrivateServer];
  }]];
  [sheet addAction:[UIAlertAction actionWithTitle:@"Back" style:UIAlertActionStyleCancel handler:nil]];
  [self presentMultiplayerAlert:sheet];
}

- (void)showPrivateServer {
  UIAlertController *editor = [UIAlertController alertControllerWithTitle:@"Private Wii Server"
      message:@"Experimental: enter a trusted compatible Wii WFC server's hostname or IPv4 address. Legacy Wii traffic is unencrypted. Changes apply after fully closing and reopening KartPad."
      preferredStyle:UIAlertControllerStyleAlert];
  [editor addTextFieldWithConfigurationHandler:^(UITextField *field) {
    field.text = KartPadPrivateServerHost();
    field.placeholder = @"Server hostname or IPv4 address";
    field.autocapitalizationType = UITextAutocapitalizationTypeNone;
    field.autocorrectionType = UITextAutocorrectionTypeNo;
  }];
  __weak KartPadTVLaunchHost *weakSelf = self;
  __weak UIAlertController *weakEditor = editor;
  [editor addAction:[UIAlertAction actionWithTitle:@"Save for Next Launch"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    NSString *host = [weakEditor.textFields.firstObject.text stringByTrimmingCharactersInSet:
        NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (KartPad::Network::IsPublicWfcDomain(host.UTF8String ?: "")) {
      [weakSelf showFailure:@"Retro Rewind already connects to Retro WFC. This setting is only for your own Wii server, so leave it empty."
          error:nil retry:^{ [weakSelf showPrivateServer]; }];
      return;
    }
    if (!KartPad::Network::ValidPrivateWfcHost(host.UTF8String ?: "")) {
      [weakSelf showFailure:@"Enter a hostname or IPv4 address without a URL scheme, path, port, or spaces."
          error:nil retry:^{ [weakSelf showPrivateServer]; }];
      return;
    }
    [NSUserDefaults.standardUserDefaults setObject:host forKey:@"KartPadPrivateWfcHost"];
    [weakSelf showGameDataState];
  }]];
  [editor addAction:[UIAlertAction actionWithTitle:@"Use Default Service Next Launch"
      style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
    [NSUserDefaults.standardUserDefaults removeObjectForKey:@"KartPadPrivateWfcHost"];
  }]];
  [editor addAction:[UIAlertAction actionWithTitle:@"Cancel" style:UIAlertActionStyleCancel handler:nil]];
  [self presentMultiplayerAlert:editor];
}

- (void)showControllerRequired:(BOOL)retroRewind {
  __weak KartPadTVLaunchHost *weakSelf = self;
  UIButton *discover = KartPadTVButton(@"Find Controller", UIColor.systemBlueColor, ^{
    [GCController startWirelessControllerDiscoveryWithCompletionHandler:^{
      dispatch_async(dispatch_get_main_queue(), ^{
        [weakSelf selectRetroRewind:retroRewind];
      });
    }];
  });
  UIButton *dsu = KartPadTVButton(@"DSU Motion…", UIColor.systemIndigoColor, ^{
    [weakSelf showDsuSettings];
  });
  UIButton *back = KartPadTVButton(@"Back", UIColor.systemGrayColor, ^{
    [weakSelf showGameDataState];
  });
  [self.root showStatus:
      @"Connect an Extended Gamepad in Apple TV Settings, or enable a DSU Motion Controller phone app on the same Wi-Fi network. The Siri Remote can operate setup screens, but it is not a supported racing controller."
                    buttons:@[discover, dsu, back]];
}

- (void)finishWithRetroRewind:(BOOL)retroRewind {
  if (!KartPadTVHasExtendedController()) {
    [self showControllerRequired:retroRewind];
    return;
  }
  NSError *error = nil;
  if (!KartPadTVWriteRuntimePaths(&error)) {
    __weak KartPadTVLaunchHost *weakSelf = self;
    [self showFailure:@"KartPad could not prepare its runtime paths."
               error:error retry:^{ [weakSelf finishWithRetroRewind:retroRewind]; }];
    return;
  }
  gKartPadTVRetroRewindSelected = retroRewind;
  [NSUserDefaults.standardUserDefaults setObject:
      retroRewind ? @"retro_rewind" : @"base" forKey:kKartPadTVProfileKey];
  self.succeeded = YES;
  self.finished = YES;
}

- (void)showFailure:(NSString *)title error:(NSError *)error
               retry:(void (^)(void))retry {
  __weak KartPadTVLaunchHost *weakSelf = self;
  NSString *detail = error.localizedDescription;
  NSString *message = (title.length > 0 && detail.length > 0)
      ? [NSString stringWithFormat:@"%@\n\n%@", title, detail]
      : (detail.length > 0 ? detail : (title ?: @"An unexpected error occurred."));
  UIButton *again = KartPadTVButton(@"Try Again", UIColor.systemBlueColor, retry);
  UIButton *back = KartPadTVButton(@"Back", UIColor.systemGrayColor, ^{
    [weakSelf showGameDataState];
  });
  [self.root showStatus:message buttons:@[again, back]];
}

- (void)installArchiveAtPath:(NSString *)archivePath {
  [self.root showStatus:@"Verifying and installing the official Retro Rewind pack…"
                    buttons:@[]];
  __weak KartPadTVLaunchHost *weakSelf = self;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    NSError *installError = nil;
    BOOL installed = [KartPadRetroRewindInstaller
        installArchiveAtURL:[NSURL fileURLWithPath:archivePath]
                    progress:^(NSString *status, double fraction) {
      dispatch_async(dispatch_get_main_queue(), ^{
        [weakSelf.root showStatus:[NSString stringWithFormat:@"%@\n%.0f%%",
            status, fraction * 100.0] buttons:@[]];
      });
    } error:&installError];
    [NSFileManager.defaultManager removeItemAtPath:archivePath error:nil];
    dispatch_async(dispatch_get_main_queue(), ^{
      if (installed) {
        [weakSelf finishWithRetroRewind:YES];
      } else {
        [weakSelf showFailure:@"Retro Rewind installation failed."
                         error:installError retry:^{ [weakSelf downloadRetroRewind]; }];
      }
    });
  });
}

- (void)downloadRetroRewind {
  [self.root showStatus:[NSString stringWithFormat:
      @"Downloading the official Retro Rewind %@ full pack…",
      KartPadRetroRewindInstaller.requiredVersion] buttons:@[]];
  __weak KartPadTVLaunchHost *weakSelf = self;
  self.downloadTask = [NSURLSession.sharedSession
      downloadTaskWithURL:KartPadRetroRewindInstaller.officialArchiveURL
        completionHandler:^(NSURL *location, NSURLResponse *response, NSError *error) {
    NSHTTPURLResponse *http = [response isKindOfClass:NSHTTPURLResponse.class]
        ? (NSHTTPURLResponse *)response : nil;
    NSError *requestError = error;
    NSString *stagedArchive = nil;
    if (requestError == nil && location != nil && http.statusCode == 200) {
      if (![http.URL.scheme.lowercaseString isEqualToString:@"https"]) {
        requestError = [NSError errorWithDomain:@"dev.kartpad.tv" code:400
            userInfo:@{NSLocalizedDescriptionKey: @"The official Retro Rewind download redirected to an insecure URL."}];
      } else {
        stagedArchive = [NSTemporaryDirectory() stringByAppendingPathComponent:
            [NSString stringWithFormat:@"KartPad-RetroRewind-%@.zip",
                                       NSUUID.UUID.UUIDString]];
        NSError *moveError = nil;
        if (![NSFileManager.defaultManager moveItemAtURL:location
            toURL:[NSURL fileURLWithPath:stagedArchive] error:&moveError]) {
          requestError = moveError;
          stagedArchive = nil;
        }
      }
    }
    dispatch_async(dispatch_get_main_queue(), ^{
      KartPadTVLaunchHost *strongSelf = weakSelf;
      if (strongSelf == nil) {
        if (stagedArchive != nil) {
          [NSFileManager.defaultManager removeItemAtPath:stagedArchive error:nil];
        }
        return;
      }
      strongSelf.downloadTask = nil;
      if (requestError != nil || stagedArchive == nil || http.statusCode != 200) {
        if (stagedArchive != nil) {
          [NSFileManager.defaultManager removeItemAtPath:stagedArchive error:nil];
        }
        NSError *shownError = requestError ?: [NSError errorWithDomain:@"dev.kartpad.tv"
            code:http.statusCode userInfo:@{NSLocalizedDescriptionKey:
                @"The official Retro Rewind download did not return a valid response."}];
        [strongSelf showFailure:@"Retro Rewind download failed." error:shownError
                          retry:^{ [weakSelf downloadRetroRewind]; }];
        return;
      }
      [strongSelf installArchiveAtPath:stagedArchive];
    });
  }];
  [self.downloadTask resume];
}

- (void)selectRetroRewind:(BOOL)retroRewind {
  if (!retroRewind) {
    [self finishWithRetroRewind:NO];
    return;
  }
  if ([KartPadRetroRewindInstaller isInstalled]) {
    [self finishWithRetroRewind:YES];
    return;
  }
  __weak KartPadTVLaunchHost *weakSelf = self;
  UIButton *download = KartPadTVButton(@"Download Official Pack",
                                       UIColor.systemPinkColor, ^{
    [weakSelf downloadRetroRewind];
  });
  UIButton *back = KartPadTVButton(@"Back", UIColor.systemGrayColor, ^{
    [weakSelf showGameDataState];
  });
  double gib = (double)KartPadRetroRewindInstaller.officialArchiveBytes /
               (1024.0 * 1024.0 * 1024.0);
  [self.root showStatus:[NSString stringWithFormat:
      @"Retro Rewind %@ is not installed. KartPad will download, hash-check, and install the official %.2f GiB full pack. The pack may be purged by tvOS and can be downloaded again.",
      KartPadRetroRewindInstaller.requiredVersion, gib]
                    buttons:@[download, back]];
}

- (BOOL)run {
  NSError *error = nil;
  [NSFileManager.defaultManager createDirectoryAtPath:KartPadTVSupportRoot()
      withIntermediateDirectories:YES attributes:nil error:&error];
  [NSFileManager.defaultManager createDirectoryAtPath:
      [KartPadTVSupportRoot() stringByAppendingPathComponent:@"Logs"]
      withIntermediateDirectories:YES attributes:nil error:&error];
  [NSFileManager.defaultManager createDirectoryAtPath:KartPadTVCacheRoot()
      withIntermediateDirectories:YES attributes:nil error:&error];
  UIWindowScene *scene = [self availableScene];
  if (scene == nil) {
    NSLog(@"[KartPad] no tvOS UIWindowScene is available");
    return NO;
  }
  self.root = [[KartPadTVSetupViewController alloc] init];
  self.window = [[UIWindow alloc] initWithWindowScene:scene];
  self.window.windowLevel = UIWindowLevelAlert + 1;
  self.window.rootViewController = self.root;
  [self.window makeKeyAndVisible];
  [self.root loadViewIfNeeded];
  [[KartPadDsuController sharedController] start];
  [self showGameDataState];
  while (!self.finished) {
    @autoreleasepool {
      [NSRunLoop.currentRunLoop runMode:NSDefaultRunLoopMode
                             beforeDate:[NSDate dateWithTimeIntervalSinceNow:0.05]];
    }
  }
  self.window.hidden = YES;
  self.window = nil;
  return self.succeeded;
}

@end

extern "C" bool KartPadMobileEnsureGameDataAvailable() {
  KartPadApplyPrivateServerAtLaunch();
  KartPadApplyCountryAtLaunch();
  SunPadDiagnosticsStart();
  if (!NSThread.isMainThread) {
    __block BOOL available = NO;
    dispatch_sync(dispatch_get_main_queue(), ^{
      available = [[[KartPadTVLaunchHost alloc] init] run];
    });
    return available;
  }
  return [[[KartPadTVLaunchHost alloc] init] run];
}

extern "C" const char *KartPadMobileSelectedRuntimeProfile() {
  return gKartPadTVRetroRewindSelected ? "retro_rewind" : "base";
}

extern "C" void KartPadMobileRuntimeHostInstall(void *sdlWindow) {
  (void)sdlWindow;
  gKartPadTVRuntimeActive = YES;
  [[KartPadPhysicalControllers sharedControllers] start];
  [[KartPadDsuController sharedController] start];
}

extern "C" void KartPadMobileRuntimeHostUninstall() {
  [[KartPadDsuController sharedController] stop];
  [[KartPadPhysicalControllers sharedControllers] stop];
  gKartPadTVRuntimeActive = NO;
}

extern "C" bool KartPadMobileReadRuntimeSettings(
    KartPadMobileRuntimeSettings *settings) {
  if (settings == nullptr) return false;
  SunPadSettings *source = SunPadSettings.sharedSettings;
  settings->aspectRatioMode = 1;
  settings->resolutionScale = source.renderScaleFloat;
  settings->showFps = source.showFPSCounter ? 1 : 0;
  return true;
}

extern "C" bool KartPadMobileReadClassicInput(
    KartPadMobileClassicInputSnapshot *snapshot) {
  return KartPadMobileReadClassicInputForPlayer(0, snapshot);
}

extern "C" bool KartPadMobileIsControllerConnected(unsigned int player) {
  if ([[KartPadPhysicalControllers sharedControllers] isPlayerConnected:player]) return true;
  return player == 0 && [KartPadDsuController sharedController].isConnected;
}

extern "C" bool KartPadMobileReadClassicInputForPlayer(
    unsigned int player, KartPadMobileClassicInputSnapshot *snapshot) {
  if (snapshot == nullptr || !gKartPadTVRuntimeActive || player >= 4) return false;
  SunPadInputState source{};
  [[KartPadPhysicalControllers sharedControllers] consumePlayer:player state:&source];
  KartPadClassicInputState adapted =
      kartpad::mobile::AdaptSunPadInput(source);
  if (player == 0) {
    [[KartPadDsuController sharedController] mergeIntoClassicInput:adapted];
  }
  snapshot->buttons = adapted.buttons;
  snapshot->leftStickX = std::clamp(static_cast<float>(adapted.leftStickX) / 127.0f,
                                   -1.0f, 1.0f);
  snapshot->leftStickY = std::clamp(static_cast<float>(adapted.leftStickY) / 127.0f,
                                   -1.0f, 1.0f);
  snapshot->rightStickX = std::clamp(static_cast<float>(adapted.rightStickX) / 127.0f,
                                    -1.0f, 1.0f);
  snapshot->rightStickY = std::clamp(static_cast<float>(adapted.rightStickY) / 127.0f,
                                    -1.0f, 1.0f);
  snapshot->connected = adapted.connected ? 1 : 0;
  return true;
}
