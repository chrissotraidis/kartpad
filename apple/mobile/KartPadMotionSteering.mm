#import "KartPadMotionSteering.h"

#import "SunPadDiagnostics.h"

#import <CoreMotion/CoreMotion.h>
#import <TargetConditionals.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <limits>

namespace {

NSString *const kEnabledKey = @"KartPadMotionSteeringEnabled";
NSString *const kInvertedKey = @"KartPadMotionSteeringInverted";
NSString *const kSensitivityKey = @"KartPadMotionSteeringSensitivity";
NSString *const kShakeTricksEnabledKey = @"KartPadShakeTricksEnabled";
NSString *const kShakeWithControllerKey = @"KartPadShakeWithController";
NSString *const kShakeSensitivityKey = @"KartPadShakeSensitivity";
constexpr NSInteger kDefaultShakeSensitivity = 1;

NSInteger ClampedShakeSensitivity(NSInteger level) {
  return std::clamp<NSInteger>(level, 0, KartPadShakeSensitivityLevels - 1);
}

double WrappedAngle(double value) {
  return std::remainder(value, 2.0 * M_PI);
}

}  // namespace

double KartPadShakeTriggerAcceleration(const NSInteger level) noexcept {
  // Keep in step with KartPadShakeDetector.LEVELS on Android.
  constexpr double kLevels[KartPadShakeSensitivityLevels] = {1.6, 1.35, 1.0, 0.75};
  return kLevels[ClampedShakeSensitivity(level)];
}

NSString *KartPadShakeSensitivityName(const NSInteger level) {
  NSArray<NSString *> *names = @[ @"Low", @"Standard", @"High", @"Very High" ];
  return names[static_cast<NSUInteger>(ClampedShakeSensitivity(level))];
}

float KartPadMotionSteeringValue(const double angle, const double center,
                                 const float sensitivity,
                                 const BOOL inverted) noexcept {
  if (!std::isfinite(angle) || !std::isfinite(center)) return 0.0f;
  const float boundedSensitivity =
      std::isfinite(sensitivity) ? std::clamp(sensitivity, 0.5f, 2.0f) : 1.0f;
  const double delta = WrappedAngle(angle - center);
  constexpr double kDeadZone = 0.045;
  const double fullLock = 0.70 / boundedSensitivity;
  const double magnitude = std::abs(delta);
  if (magnitude <= kDeadZone) return 0.0f;
  double value = std::copysign(
      std::min(1.0, (magnitude - kDeadZone) / (fullLock - kDeadZone)), delta);
  if (inverted) value = -value;
  return static_cast<float>(value);
}

KartPadShakeAction KartPadShakeActionForSample(
    const double accelerationMagnitude, const double timestamp,
    const bool armed, const double lastTriggerTimestamp,
    const double triggerAcceleration) noexcept {
  if (!std::isfinite(accelerationMagnitude) || accelerationMagnitude < 0.0 ||
      !std::isfinite(timestamp)) {
    return KartPadShakeAction::None;
  }

  constexpr double kRearmAcceleration = 0.35;
  constexpr double kCooldownSeconds = 0.45;
  if (accelerationMagnitude <= kRearmAcceleration) {
    return KartPadShakeAction::Rearm;
  }
  if (!armed || accelerationMagnitude < triggerAcceleration) {
    return KartPadShakeAction::None;
  }
  if (lastTriggerTimestamp >= 0.0 &&
      timestamp - lastTriggerTimestamp < kCooldownSeconds) {
    return KartPadShakeAction::Disarm;
  }
  return KartPadShakeAction::Trigger;
}

@implementation KartPadMotionSteering {
#if TARGET_OS_IOS
  CMMotionManager *_motionManager;
  NSOperationQueue *_motionQueue;
#endif
  std::atomic<double> _lastAngle;
  std::atomic<double> _centerAngle;
  std::atomic<float> _steering;
  std::atomic_bool _calibrated;
  std::atomic_bool _enabled;
  std::atomic_bool _inverted;
  std::atomic<float> _sensitivity;
  std::atomic_bool _shakeTricksEnabled;
  std::atomic_bool _shakeArmed;
  std::atomic<double> _lastShakeTimestamp;
  std::atomic_bool _shakePending;
  std::atomic<double> _shakeTrigger;
}

+ (instancetype)sharedSteering {
  static KartPadMotionSteering *steering = nil;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    steering = [[KartPadMotionSteering alloc] init];
  });
  return steering;
}

- (instancetype)init {
  self = [super init];
  if (self != nil) {
#if TARGET_OS_IOS
    _motionManager = [[CMMotionManager alloc] init];
    _motionManager.deviceMotionUpdateInterval = 1.0 / 60.0;
    _motionQueue = [[NSOperationQueue alloc] init];
    _motionQueue.name = @"dev.kartpad.motion-steering";
    _motionQueue.maxConcurrentOperationCount = 1;
#endif
    _lastAngle.store(std::numeric_limits<double>::quiet_NaN());
    _centerAngle.store(0.0);
    _steering.store(0.0f);
    _calibrated.store(false);
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    _enabled.store([defaults boolForKey:kEnabledKey]);
    _inverted.store([defaults boolForKey:kInvertedKey]);
    if ([defaults objectForKey:kSensitivityKey] == nil) {
      [defaults setFloat:1.0f forKey:kSensitivityKey];
      _sensitivity.store(1.0f);
    } else {
      const float rawSensitivity = [defaults floatForKey:kSensitivityKey];
      _sensitivity.store(std::isfinite(rawSensitivity)
          ? std::clamp(rawSensitivity, 0.5f, 2.0f) : 1.0f);
    }
    _shakeTricksEnabled.store([defaults boolForKey:kShakeTricksEnabledKey]);
    _shakeArmed.store(false);
    _lastShakeTimestamp.store(-1.0);
    _shakePending.store(false);
    const NSInteger level = [defaults objectForKey:kShakeSensitivityKey] == nil
        ? kDefaultShakeSensitivity
        : [defaults integerForKey:kShakeSensitivityKey];
    _shakeTrigger.store(KartPadShakeTriggerAcceleration(level));
  }
  return self;
}

- (BOOL)isSensorAvailable {
#if TARGET_OS_IOS
  return _motionManager.deviceMotionAvailable;
#else
  return NO;
#endif
}

- (BOOL)isEnabled {
  return _enabled.load(std::memory_order_relaxed);
}

- (void)setEnabled:(BOOL)enabled {
  [NSUserDefaults.standardUserDefaults setBool:enabled forKey:kEnabledKey];
  _enabled.store(enabled, std::memory_order_relaxed);
  if (enabled || self.shakeTricksEnabled) {
    [self start];
  } else {
    [self stop];
  }
  SunPadLog(@"motion steering enabled=%d sensor=%d", enabled,
            self.sensorAvailable);
}

- (BOOL)isInverted {
  return _inverted.load(std::memory_order_relaxed);
}

- (void)setInverted:(BOOL)inverted {
  [NSUserDefaults.standardUserDefaults setBool:inverted forKey:kInvertedKey];
  _inverted.store(inverted, std::memory_order_relaxed);
}

- (float)sensitivity {
  return _sensitivity.load(std::memory_order_relaxed);
}

- (void)setSensitivity:(float)sensitivity {
  const float clamped =
      std::isfinite(sensitivity) ? std::clamp(sensitivity, 0.5f, 2.0f) : 1.0f;
  [NSUserDefaults.standardUserDefaults setFloat:clamped forKey:kSensitivityKey];
  _sensitivity.store(clamped, std::memory_order_relaxed);
}

- (BOOL)isShakeTricksEnabled {
  return _shakeTricksEnabled.load(std::memory_order_relaxed);
}

- (BOOL)shakeWithController {
  return [NSUserDefaults.standardUserDefaults boolForKey:kShakeWithControllerKey];
}

- (void)setShakeWithController:(BOOL)value {
  [NSUserDefaults.standardUserDefaults setBool:value forKey:kShakeWithControllerKey];
}

- (NSInteger)shakeSensitivity {
  NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
  if ([defaults objectForKey:kShakeSensitivityKey] == nil) return kDefaultShakeSensitivity;
  return ClampedShakeSensitivity([defaults integerForKey:kShakeSensitivityKey]);
}

- (void)setShakeSensitivity:(NSInteger)level {
  const NSInteger clamped = ClampedShakeSensitivity(level);
  [NSUserDefaults.standardUserDefaults setInteger:clamped forKey:kShakeSensitivityKey];
  _shakeTrigger.store(KartPadShakeTriggerAcceleration(clamped), std::memory_order_relaxed);
}

- (void)setShakeTricksEnabled:(BOOL)enabled {
  [NSUserDefaults.standardUserDefaults setBool:enabled
                                        forKey:kShakeTricksEnabledKey];
  _shakeTricksEnabled.store(enabled, std::memory_order_relaxed);
  _shakeArmed.store(false, std::memory_order_relaxed);
  _lastShakeTimestamp.store(-1.0, std::memory_order_relaxed);
  _shakePending.store(false, std::memory_order_relaxed);
  if (enabled || self.enabled) {
    [self start];
  } else {
    [self stop];
  }
  SunPadLog(@"shake tricks enabled=%d sensor=%d", enabled,
            self.sensorAvailable);
}

- (float)currentSteering {
  return self.enabled ? _steering.load(std::memory_order_relaxed) : 0.0f;
}

- (BOOL)consumeShakeTrick {
  if (!self.shakeTricksEnabled) return NO;
  return _shakePending.exchange(false, std::memory_order_acq_rel);
}

- (void)start {
#if TARGET_OS_IOS
  if ((!self.enabled && !self.shakeTricksEnabled) || !self.sensorAvailable ||
      _motionManager.deviceMotionActive) {
    return;
  }
  _calibrated.store(false, std::memory_order_relaxed);
  _steering.store(0.0f, std::memory_order_relaxed);
  __weak KartPadMotionSteering *weakSelf = self;
  [_motionManager startDeviceMotionUpdatesToQueue:_motionQueue
                                      withHandler:^(CMDeviceMotion *motion,
                                                    NSError *error) {
    KartPadMotionSteering *strongSelf = weakSelf;
    if (strongSelf == nil || error != nil) return;
    const CMAcceleration gravity = motion.gravity;
    // Flat devices have no useful steering angle, but can still shake to trick.
    if (std::hypot(gravity.x, gravity.y) >= 0.08) {
      const double angle = std::atan2(gravity.y, gravity.x);
      strongSelf->_lastAngle.store(angle, std::memory_order_relaxed);
      if (!strongSelf->_calibrated.exchange(true, std::memory_order_relaxed)) {
        strongSelf->_centerAngle.store(angle, std::memory_order_relaxed);
      }
      const float value = KartPadMotionSteeringValue(
          angle, strongSelf->_centerAngle.load(std::memory_order_relaxed),
          strongSelf.sensitivity, strongSelf.inverted);
      strongSelf->_steering.store(value, std::memory_order_relaxed);
    } else {
      strongSelf->_steering.store(0.0f, std::memory_order_relaxed);
    }

    if (strongSelf->_shakeTricksEnabled.load(std::memory_order_relaxed)) {
      const CMAcceleration acceleration = motion.userAcceleration;
      const double magnitude = std::sqrt(
          acceleration.x * acceleration.x + acceleration.y * acceleration.y +
          acceleration.z * acceleration.z);
      const KartPadShakeAction action = KartPadShakeActionForSample(
          magnitude, motion.timestamp,
          strongSelf->_shakeArmed.load(std::memory_order_relaxed),
          strongSelf->_lastShakeTimestamp.load(std::memory_order_relaxed),
          strongSelf->_shakeTrigger.load(std::memory_order_relaxed));
      if (action == KartPadShakeAction::Rearm) {
        strongSelf->_shakeArmed.store(true, std::memory_order_relaxed);
      } else if (action == KartPadShakeAction::Disarm) {
        strongSelf->_shakeArmed.store(false, std::memory_order_relaxed);
      } else if (action == KartPadShakeAction::Trigger) {
        strongSelf->_shakeArmed.store(false, std::memory_order_relaxed);
        strongSelf->_lastShakeTimestamp.store(motion.timestamp,
                                               std::memory_order_relaxed);
        strongSelf->_shakePending.store(true, std::memory_order_release);
      }
    }
  }];
  SunPadLog(@"motion input started");
#endif
}

- (void)stop {
#if TARGET_OS_IOS
  [_motionManager stopDeviceMotionUpdates];
  [_motionQueue waitUntilAllOperationsAreFinished];
#endif
  _steering.store(0.0f, std::memory_order_relaxed);
  _calibrated.store(false, std::memory_order_relaxed);
  _shakeArmed.store(false, std::memory_order_relaxed);
  _lastShakeTimestamp.store(-1.0, std::memory_order_relaxed);
  _shakePending.store(false, std::memory_order_relaxed);
}

- (void)recenter {
  const double angle = _lastAngle.load(std::memory_order_relaxed);
  if (!std::isfinite(angle)) return;
  _centerAngle.store(angle, std::memory_order_relaxed);
  _steering.store(0.0f, std::memory_order_relaxed);
  _calibrated.store(true, std::memory_order_relaxed);
  SunPadLog(@"motion steering recentered");
}

@end
