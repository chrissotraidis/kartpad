// Included by apple/ios/KartPadRuntimeOverlayHost.mm and apple/tvos/KartPadTVRuntimeHost.mm
// so both Apple mobile hosts share the exact DSU (Cemuhook) motion controller client (#91)
// without changing external runtime CMake source lists.
#pragma once

#import "KartPadClassicInput.h"
#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

#include "kartpad/input/dsu_client.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

static NSString *const kKartPadDsuEnabledKey = @"KartPadDsuEnabled";
static NSString *const kKartPadDsuHostKey = @"KartPadDsuHost";
static NSString *const kKartPadDsuPortKey = @"KartPadDsuPort";
static NSString *const kKartPadDsuSlotKey = @"KartPadDsuSlot";
static NSString *const kKartPadDsuSensitivityKey = @"KartPadDsuSensitivity";
static NSString *const kKartPadDsuInvertedKey = @"KartPadDsuInverted";

@interface KartPadDsuController : NSObject
+ (instancetype)sharedController;
@property(nonatomic, assign, getter=isEnabled) BOOL enabled;
@property(nonatomic, copy) NSString *serverHost;
@property(nonatomic, assign) NSInteger serverPort;
@property(nonatomic, assign) NSInteger padSlot;
@property(nonatomic, assign) float sensitivity;
@property(nonatomic, assign, getter=isInverted) BOOL inverted;
@property(nonatomic, readonly, getter=isConnected) BOOL connected;
- (void)start;
- (void)stop;
- (void)recenter;
- (NSString *)statusSummary;
- (BOOL)mergeIntoClassicInput:(KartPadClassicInputState &)state;
@end

@implementation KartPadDsuController {
  std::mutex _mutex;
  std::thread _worker;
  std::atomic_bool _running;
  std::atomic_bool _recenterRequested;
  std::atomic_bool _connected;
  std::atomic_bool _pendingTrick;
  std::atomic_bool _cachedEnabled;
  std::atomic<float> _cachedSensitivity;
  std::atomic_bool _cachedInverted;
  std::atomic<uint64_t> _packetsReceived;
  kartpad::input::dsu::RacingState _latestState;
  BOOL _hostActive;
}

+ (instancetype)sharedController {
  static KartPadDsuController *controller = nil;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    controller = [[KartPadDsuController alloc] init];
  });
  return controller;
}

- (instancetype)init {
  self = [super init];
  if (self != nil) {
    _running.store(false, std::memory_order_relaxed);
    _recenterRequested.store(false, std::memory_order_relaxed);
    _connected.store(false, std::memory_order_relaxed);
    _pendingTrick.store(false, std::memory_order_relaxed);
    _cachedEnabled.store([self isEnabled], std::memory_order_relaxed);
    _cachedSensitivity.store([self sensitivity], std::memory_order_relaxed);
    _cachedInverted.store([self isInverted], std::memory_order_relaxed);
    _packetsReceived.store(0, std::memory_order_relaxed);
    _hostActive = NO;
    NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
    [center addObserver:self
               selector:@selector(handleWillResignActive:)
                   name:UIApplicationWillResignActiveNotification
                 object:nil];
    [center addObserver:self
               selector:@selector(handleDidBecomeActive:)
                   name:UIApplicationDidBecomeActiveNotification
                 object:nil];
  }
  return self;
}

- (void)dealloc {
  [NSNotificationCenter.defaultCenter removeObserver:self];
  [self stopWorkerAndClearState];
}

- (void)handleWillResignActive:(NSNotification *)notification {
  (void)notification;
  [self stopWorkerAndClearState];
}

- (void)handleDidBecomeActive:(NSNotification *)notification {
  (void)notification;
  if (_hostActive && self.enabled) {
    [self startWorker];
  }
}

- (BOOL)isEnabled {
  return [NSUserDefaults.standardUserDefaults boolForKey:kKartPadDsuEnabledKey];
}

- (void)setEnabled:(BOOL)enabled {
  _cachedEnabled.store(enabled != NO, std::memory_order_release);
  [NSUserDefaults.standardUserDefaults setBool:enabled forKey:kKartPadDsuEnabledKey];
  if (!enabled) {
    [self stopWorkerAndClearState];
  } else if (_hostActive) {
    [self restartWorker];
  }
}

- (NSString *)serverHost {
  NSString *saved = [NSUserDefaults.standardUserDefaults stringForKey:kKartPadDsuHostKey];
  saved = [saved stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
  return saved.length > 0 ? saved : @"127.0.0.1";
}

- (void)setServerHost:(NSString *)serverHost {
  NSString *clean = [serverHost stringByTrimmingCharactersInSet:
      NSCharacterSet.whitespaceAndNewlineCharacterSet];
  if (clean.length == 0) clean = @"127.0.0.1";
  [NSUserDefaults.standardUserDefaults setObject:clean forKey:kKartPadDsuHostKey];
  if (_hostActive && self.enabled) [self restartWorker];
}

- (NSInteger)serverPort {
  NSInteger saved = [NSUserDefaults.standardUserDefaults integerForKey:kKartPadDsuPortKey];
  if (saved <= 0 || saved > 65535) return kartpad::input::dsu::kDefaultPort;
  return saved;
}

- (void)setServerPort:(NSInteger)serverPort {
  NSInteger clamped = (serverPort > 0 && serverPort <= 65535)
      ? serverPort : kartpad::input::dsu::kDefaultPort;
  [NSUserDefaults.standardUserDefaults setInteger:clamped forKey:kKartPadDsuPortKey];
  if (_hostActive && self.enabled) [self restartWorker];
}

- (NSInteger)padSlot {
  NSInteger saved = [NSUserDefaults.standardUserDefaults integerForKey:kKartPadDsuSlotKey];
  return std::clamp<NSInteger>(saved, 0, 3);
}

- (void)setPadSlot:(NSInteger)padSlot {
  [NSUserDefaults.standardUserDefaults setInteger:std::clamp<NSInteger>(padSlot, 0, 3)
                                           forKey:kKartPadDsuSlotKey];
  if (_hostActive && self.enabled) [self restartWorker];
}

- (float)sensitivity {
  NSNumber *saved = [NSUserDefaults.standardUserDefaults objectForKey:kKartPadDsuSensitivityKey];
  if (saved == nil) return 1.0f;
  return std::clamp(saved.floatValue, 0.5f, 2.5f);
}

- (void)setSensitivity:(float)sensitivity {
  const float clamped = std::clamp(sensitivity, 0.5f, 2.5f);
  _cachedSensitivity.store(clamped, std::memory_order_release);
  [NSUserDefaults.standardUserDefaults setFloat:clamped
                                         forKey:kKartPadDsuSensitivityKey];
}

- (BOOL)isInverted {
  return [NSUserDefaults.standardUserDefaults boolForKey:kKartPadDsuInvertedKey];
}

- (void)setInverted:(BOOL)inverted {
  _cachedInverted.store(inverted != NO, std::memory_order_release);
  [NSUserDefaults.standardUserDefaults setBool:inverted forKey:kKartPadDsuInvertedKey];
}

- (BOOL)isConnected {
  return _cachedEnabled.load(std::memory_order_acquire) &&
         _connected.load(std::memory_order_acquire);
}

- (void)start {
  _hostActive = YES;
  if (self.enabled) {
    [self startWorker];
  }
}

- (void)stop {
  _hostActive = NO;
  [self stopWorkerAndClearState];
}

- (void)recenter {
  _recenterRequested.store(true, std::memory_order_release);
}

- (NSString *)statusSummary {
  if (!self.enabled) {
    return @"Off";
  }
  NSString *endpoint = [NSString stringWithFormat:@"%@:%ld · Slot %ld",
      self.serverHost, (long)self.serverPort, (long)self.padSlot];
  if (_connected.load(std::memory_order_acquire)) {
    return [NSString stringWithFormat:@"Connected · %@", endpoint];
  }
  return [NSString stringWithFormat:@"Waiting for %@", endpoint];
}

- (void)restartWorker {
  [self stopWorkerAndClearState];
  [self startWorker];
}

- (void)startWorker {
  if (_running.exchange(true, std::memory_order_acq_rel)) {
    return;
  }
  if (_worker.joinable()) {
    _worker.join();
  }
  const std::string host = self.serverHost.UTF8String ?: "127.0.0.1";
  const uint16_t port = static_cast<uint16_t>(self.serverPort);
  const uint8_t slot = static_cast<uint8_t>(self.padSlot);
  __weak KartPadDsuController *weakSelf = self;
  _worker = std::thread([weakSelf, host, port, slot]() {
    kartpad::input::dsu::UdpClient client(350, 1000);
    if (!client.Open(host, port, slot)) {
      NSLog(@"[KartPadDSU] unable to open UDP socket for %s:%u slot=%u",
            host.c_str(), static_cast<unsigned>(port), static_cast<unsigned>(slot));
      if (KartPadDsuController *strong = weakSelf) {
        strong->_running.store(false, std::memory_order_release);
        strong->_connected.store(false, std::memory_order_release);
      }
      return;
    }
    while (true) {
      KartPadDsuController *strong = weakSelf;
      if (strong == nil || !strong->_running.load(std::memory_order_acquire)) {
        break;
      }
      client.SetSensitivity(strong->_cachedSensitivity.load(std::memory_order_acquire));
      client.SetInverted(strong->_cachedInverted.load(std::memory_order_acquire));
      if (strong->_recenterRequested.exchange(false, std::memory_order_acq_rel)) {
        client.CalibrateCenter();
      }
      const auto nowMs = static_cast<uint64_t>(
          std::chrono::duration_cast<std::chrono::milliseconds>(
              std::chrono::steady_clock::now().time_since_epoch())
              .count());
      const kartpad::input::dsu::RacingState sample = client.Poll(nowMs);
      strong->_connected.store(sample.connected, std::memory_order_release);
      strong->_packetsReceived.store(client.PacketsReceived(), std::memory_order_relaxed);
      if (sample.trickPulse) {
        strong->_pendingTrick.store(true, std::memory_order_release);
      }
      {
        std::lock_guard<std::mutex> lock(strong->_mutex);
        strong->_latestState = sample;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(4));
    }
    client.Close();
  });
}

- (void)stopWorkerAndClearState {
  _running.store(false, std::memory_order_release);
  if (_worker.joinable()) {
    _worker.join();
  }
  _connected.store(false, std::memory_order_release);
  _pendingTrick.store(false, std::memory_order_release);
  {
    std::lock_guard<std::mutex> lock(_mutex);
    _latestState = {};
  }
}

- (BOOL)mergeIntoClassicInput:(KartPadClassicInputState &)state {
  if (!_cachedEnabled.load(std::memory_order_acquire) ||
      !_connected.load(std::memory_order_acquire)) {
    return NO;
  }
  kartpad::input::dsu::RacingState sample{};
  {
    std::lock_guard<std::mutex> lock(_mutex);
    sample = _latestState;
  }
  if (!sample.connected) {
    return NO;
  }
  const bool trick = sample.trickPulse ||
      _pendingTrick.exchange(false, std::memory_order_acq_rel);
  state.connected = true;
  if (sample.accelerate) state.buttons |= kartpad::mobile::kClassicButtonA;
  if (sample.brake) state.buttons |= kartpad::mobile::kClassicButtonB;
  if (sample.drift) state.buttons |= kartpad::mobile::kClassicButtonR;
  if (sample.item) state.buttons |= kartpad::mobile::kClassicButtonL;
  if (sample.lookBack) state.buttons |= kartpad::mobile::kClassicButtonZr;
  if (sample.pause) state.buttons |= kartpad::mobile::kClassicButtonPlus;
  if (trick) state.buttons |= kartpad::mobile::kClassicButtonUp;
  // Let a physical stick take priority if actively deflected; otherwise apply DSU tilt.
  if (std::abs(static_cast<int>(state.leftStickX)) < 12) {
    const long scaled = std::lround(std::clamp(sample.steer, -1.0f, 1.0f) * 127.0f);
    state.leftStickX = static_cast<std::int8_t>(std::clamp<long>(scaled, -127, 127));
  }
  return YES;
}

@end
