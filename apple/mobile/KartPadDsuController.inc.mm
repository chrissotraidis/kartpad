// Included by apple/ios/KartPadRuntimeOverlayHost.mm and apple/tvos/KartPadTVRuntimeHost.mm
// so both Apple mobile hosts share the exact DSU (Cemuhook) motion controller client (#91)
// without changing external runtime CMake source lists.
#pragma once

#import "KartPadClassicInput.h"
#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

#include "kartpad/input/dsu_client.h"

#include <netdb.h>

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
  std::recursive_mutex _lifecycleMutex;
  std::thread _worker;
  std::atomic_bool _running;
  std::atomic_bool _recenterRequested;
  std::atomic_bool _connected;
  std::atomic_bool _pendingTrick;
  std::atomic_bool _cachedEnabled;
  std::atomic<float> _cachedSensitivity;
  std::atomic_bool _cachedInverted;
  std::atomic<uint64_t> _packetsReceived;
  std::atomic<uint64_t> _resolveGeneration;
  std::atomic_bool _resolvedReady;
  std::atomic_bool _resolveInFlight;
  std::atomic<uint32_t> _resolvedIpv4NetOrder;
  kartpad::input::dsu::RacingState _latestState;
  uint8_t _latestButtons1;
  uint8_t _latestDpadUp;
  uint8_t _latestDpadRight;
  uint8_t _latestDpadDown;
  uint8_t _latestDpadLeft;
  uint8_t _latestLeftStickX;
  uint8_t _latestLeftStickY;
  uint8_t _latestRightStickX;
  uint8_t _latestRightStickY;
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
    _resolveGeneration.store(0, std::memory_order_relaxed);
    _resolvedReady.store(false, std::memory_order_relaxed);
    _resolveInFlight.store(false, std::memory_order_relaxed);
    _resolvedIpv4NetOrder.store(0, std::memory_order_relaxed);
    _latestButtons1 = 0;
    _latestDpadUp = 0;
    _latestDpadRight = 0;
    _latestDpadDown = 0;
    _latestDpadLeft = 0;
    _latestLeftStickX = 128;
    _latestLeftStickY = 128;
    _latestRightStickX = 128;
    _latestRightStickY = 128;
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
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  [self stopWorkerAndClearState];
}

- (void)handleDidBecomeActive:(NSNotification *)notification {
  (void)notification;
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  if (_hostActive && self.enabled) {
    [self startWorker];
  }
}

- (BOOL)isEnabled {
  return [NSUserDefaults.standardUserDefaults boolForKey:kKartPadDsuEnabledKey];
}

- (void)setEnabled:(BOOL)enabled {
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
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
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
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
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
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
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  [NSUserDefaults.standardUserDefaults setInteger:std::clamp<NSInteger>(padSlot, 0, 3)
                                           forKey:kKartPadDsuSlotKey];
  if (_hostActive && self.enabled) [self restartWorker];
}

- (float)sensitivity {
  NSNumber *saved = [NSUserDefaults.standardUserDefaults objectForKey:kKartPadDsuSensitivityKey];
  if (saved == nil) return 1.0f;
  const float raw = saved.floatValue;
  return std::isfinite(raw) ? std::clamp(raw, 0.5f, 2.5f) : 1.0f;
}

- (void)setSensitivity:(float)sensitivity {
  const float clamped =
      std::isfinite(sensitivity) ? std::clamp(sensitivity, 0.5f, 2.5f) : 1.0f;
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
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  _hostActive = YES;
  if (self.enabled) {
    [self startWorker];
  }
}

- (void)stop {
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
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
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  [self stopWorkerAndClearState];
  [self startWorker];
}

- (void)startWorker {
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  if (_running.exchange(true, std::memory_order_acq_rel)) {
    return;
  }
  if (_worker.joinable()) {
    _worker.join();
  }
  const std::string host = self.serverHost.UTF8String ?: "127.0.0.1";
  const uint16_t port = static_cast<uint16_t>(self.serverPort);
  const uint8_t slot = static_cast<uint8_t>(self.padSlot);
  const uint64_t resolveGen = _resolveGeneration.fetch_add(1, std::memory_order_acq_rel) + 1;
  _resolvedReady.store(false, std::memory_order_release);
  _resolveInFlight.store(false, std::memory_order_release);
  _resolvedIpv4NetOrder.store(0, std::memory_order_release);
  __weak KartPadDsuController *weakSelf = self;
  _worker = std::thread([weakSelf, host, port, slot, resolveGen]() {
    if (port == 0) {
      if (KartPadDsuController *strong = weakSelf) {
        strong->_running.store(false, std::memory_order_release);
        strong->_connected.store(false, std::memory_order_release);
      }
      return;
    }
    // Check IPv4 literal immediately; defer hostname DNS to a detached utility queue so
    // stopWorkerAndClearState -> _worker.join() never blocks the main thread on slow DNS (#91).
    in_addr literalAddr{};
    const bool isLiteralIpv4 = (::inet_pton(AF_INET, host.c_str(), &literalAddr) == 1);
    if (isLiteralIpv4) {
      if (KartPadDsuController *strong = weakSelf) {
        strong->_resolvedIpv4NetOrder.store(literalAddr.s_addr, std::memory_order_release);
        strong->_resolvedReady.store(true, std::memory_order_release);
      }
    }
    int fd = ::socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
      NSLog(@"[KartPadDSU] unable to create UDP socket for %s:%u", host.c_str(), static_cast<unsigned>(port));
      if (KartPadDsuController *strong = weakSelf) {
        strong->_running.store(false, std::memory_order_release);
        strong->_connected.store(false, std::memory_order_release);
      }
      return;
    }
    const int flags = ::fcntl(fd, F_GETFL, 0);
    sockaddr_in local{};
    local.sin_family = AF_INET;
    local.sin_addr.s_addr = htonl(INADDR_ANY);
    local.sin_port = 0;
    if (flags < 0 || ::fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0 ||
        ::bind(fd, reinterpret_cast<const sockaddr *>(&local), sizeof(local)) < 0) {
      ::close(fd);
      NSLog(@"[KartPadDSU] unable to bind UDP socket for %s:%u", host.c_str(), static_cast<unsigned>(port));
      if (KartPadDsuController *strong = weakSelf) {
        strong->_running.store(false, std::memory_order_release);
        strong->_connected.store(false, std::memory_order_release);
      }
      return;
    }

    sockaddr_in remote{};
    remote.sin_family = AF_INET;
    remote.sin_port = htons(port);
    const uint8_t maskedSlot = static_cast<uint8_t>(slot & 0x03u);
    constexpr uint32_t kClientId = 0x4B504431u;
    constexpr uint64_t kRenewIntervalMs = 1000;
    constexpr uint64_t kResolveRetryMs = 3000;
    uint64_t lastSubscribeMs = 0;
    uint64_t lastResolveAttemptMs = 0;
    uint64_t packetsReceived = 0;
    kartpad::input::dsu::SessionProcessor processor(350);
    kartpad::input::dsu::PadPacket latestPad{};
    std::array<uint8_t, 512> buffer{};

    while (true) {
      KartPadDsuController *strong = weakSelf;
      if (strong == nil || !strong->_running.load(std::memory_order_acquire)) {
        break;
      }
      const auto nowMs = static_cast<uint64_t>(
          std::chrono::duration_cast<std::chrono::milliseconds>(
              std::chrono::steady_clock::now().time_since_epoch())
              .count());
      if (!strong->_resolvedReady.load(std::memory_order_acquire)) {
        if (!isLiteralIpv4 && !strong->_resolveInFlight.load(std::memory_order_acquire) &&
            (lastResolveAttemptMs == 0 || (nowMs >= lastResolveAttemptMs && nowMs - lastResolveAttemptMs >= kResolveRetryMs))) {
          lastResolveAttemptMs = nowMs;
          strong->_resolveInFlight.store(true, std::memory_order_release);
          dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            in_addr addr{};
            bool ok = false;
            addrinfo hints{};
            hints.ai_family = AF_INET;
            hints.ai_socktype = SOCK_DGRAM;
            addrinfo *res = nullptr;
            if (::getaddrinfo(host.c_str(), nullptr, &hints, &res) == 0 && res != nullptr) {
              for (addrinfo *it = res; it != nullptr; it = it->ai_next) {
                if (it->ai_family == AF_INET && it->ai_addr != nullptr) {
                  addr = reinterpret_cast<const sockaddr_in *>(it->ai_addr)->sin_addr;
                  ok = true;
                  break;
                }
              }
              ::freeaddrinfo(res);
            }
            if (KartPadDsuController *s = weakSelf) {
              if (s->_resolveGeneration.load(std::memory_order_acquire) == resolveGen) {
                if (ok) {
                  s->_resolvedIpv4NetOrder.store(addr.s_addr, std::memory_order_release);
                  s->_resolvedReady.store(true, std::memory_order_release);
                } else {
                  NSLog(@"[KartPadDSU] unable to resolve host %s:%u slot=%u",
                        host.c_str(), static_cast<unsigned>(port), static_cast<unsigned>(slot));
                }
                s->_resolveInFlight.store(false, std::memory_order_release);
              }
            }
          });
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(4));
        continue;
      }
      remote.sin_addr.s_addr = strong->_resolvedIpv4NetOrder.load(std::memory_order_acquire);

      processor.SetSensitivity(strong->_cachedSensitivity.load(std::memory_order_acquire));
      processor.SetInverted(strong->_cachedInverted.load(std::memory_order_acquire));
      if (strong->_recenterRequested.exchange(false, std::memory_order_acq_rel)) {
        processor.CalibrateCenter();
      }
      if (lastSubscribeMs == 0 || (nowMs >= lastSubscribeMs && nowMs - lastSubscribeMs >= kRenewIntervalMs)) {
        const auto req = kartpad::input::dsu::BuildPadSubscribeRequest(kClientId, maskedSlot);
        const ssize_t sent = ::sendto(fd, req.data(), req.size(), 0,
                                      reinterpret_cast<const sockaddr *>(&remote), sizeof(remote));
        if (sent == static_cast<ssize_t>(req.size())) {
          lastSubscribeMs = nowMs;
        }
      }
      for (int limit = 0; limit < 32; ++limit) {
        sockaddr_in from{};
        socklen_t fromLen = sizeof(from);
        const ssize_t n = ::recvfrom(fd, buffer.data(), buffer.size(), 0,
                                     reinterpret_cast<sockaddr *>(&from), &fromLen);
        if (n <= 0) {
          break;
        }
        if (from.sin_addr.s_addr != remote.sin_addr.s_addr || from.sin_port != remote.sin_port) {
          continue;
        }
        auto parsed = kartpad::input::dsu::ParsePadPacket(buffer.data(), static_cast<size_t>(n));
        if (!parsed.has_value() || parsed->slot != maskedSlot) {
          continue;
        }
        if (processor.Ingest(*parsed, nowMs)) {
          packetsReceived += 1;
          latestPad = *parsed;
        }
      }
      const kartpad::input::dsu::RacingState sample = processor.Sample(nowMs);
      strong->_connected.store(sample.connected, std::memory_order_release);
      strong->_packetsReceived.store(packetsReceived, std::memory_order_relaxed);
      if (sample.trickPulse) {
        strong->_pendingTrick.store(true, std::memory_order_release);
      }
      {
        std::lock_guard<std::mutex> lock(strong->_mutex);
        strong->_latestState = sample;
        if (sample.connected) {
          strong->_latestButtons1 = latestPad.buttons1;
          strong->_latestDpadUp = latestPad.dpadUp;
          strong->_latestDpadRight = latestPad.dpadRight;
          strong->_latestDpadDown = latestPad.dpadDown;
          strong->_latestDpadLeft = latestPad.dpadLeft;
          strong->_latestLeftStickX = latestPad.leftStickX;
          strong->_latestLeftStickY = latestPad.leftStickY;
          strong->_latestRightStickX = latestPad.rightStickX;
          strong->_latestRightStickY = latestPad.rightStickY;
        } else {
          strong->_latestButtons1 = 0;
          strong->_latestDpadUp = 0;
          strong->_latestDpadRight = 0;
          strong->_latestDpadDown = 0;
          strong->_latestDpadLeft = 0;
          strong->_latestLeftStickX = 128;
          strong->_latestLeftStickY = 128;
          strong->_latestRightStickX = 128;
          strong->_latestRightStickY = 128;
        }
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(4));
    }
    ::close(fd);
  });
}

- (void)stopWorkerAndClearState {
  std::lock_guard<std::recursive_mutex> lifecycleLock(_lifecycleMutex);
  _running.store(false, std::memory_order_release);
  if (_worker.joinable()) {
    _worker.join();
  }
  _connected.store(false, std::memory_order_release);
  _pendingTrick.store(false, std::memory_order_release);
  {
    std::lock_guard<std::mutex> lock(_mutex);
    _latestState = {};
    _latestButtons1 = 0;
    _latestDpadUp = 0;
    _latestDpadRight = 0;
    _latestDpadDown = 0;
    _latestDpadLeft = 0;
    _latestLeftStickX = 128;
    _latestLeftStickY = 128;
    _latestRightStickX = 128;
    _latestRightStickY = 128;
  }
}

- (BOOL)mergeIntoClassicInput:(KartPadClassicInputState &)state {
  if (!_cachedEnabled.load(std::memory_order_acquire) ||
      !_connected.load(std::memory_order_acquire)) {
    return NO;
  }
  kartpad::input::dsu::RacingState sample{};
  uint8_t buttons1 = 0;
  uint8_t dpadUp = 0, dpadRight = 0, dpadDown = 0, dpadLeft = 0;
  uint8_t lsx = 128, lsy = 128, rsx = 128, rsy = 128;
  {
    std::lock_guard<std::mutex> lock(_mutex);
    sample = _latestState;
    buttons1 = _latestButtons1;
    dpadUp = _latestDpadUp;
    dpadRight = _latestDpadRight;
    dpadDown = _latestDpadDown;
    dpadLeft = _latestDpadLeft;
    lsx = _latestLeftStickX;
    lsy = _latestLeftStickY;
    rsx = _latestRightStickX;
    rsy = _latestRightStickY;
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
  if ((buttons1 & 0x01u) != 0u) state.buttons |= kartpad::mobile::kClassicButtonMinus;
  if (trick || (buttons1 & 0x10u) != 0u || dpadUp >= 128u) state.buttons |= kartpad::mobile::kClassicButtonUp;
  if ((buttons1 & 0x20u) != 0u || dpadRight >= 128u) state.buttons |= kartpad::mobile::kClassicButtonRight;
  if ((buttons1 & 0x40u) != 0u || dpadDown >= 128u) state.buttons |= kartpad::mobile::kClassicButtonDown;
  if ((buttons1 & 0x80u) != 0u || dpadLeft >= 128u) state.buttons |= kartpad::mobile::kClassicButtonLeft;

  auto decodeStickPair = [](uint8_t rawX, uint8_t rawY) -> std::pair<std::int8_t, std::int8_t> {
    // Motion-only DSU servers (phone gyro apps, etc.) leave analog stick bytes zeroed (0, 0);
    // a real DualShock/Switch stick centers at (128, 128) and has a circular gate, never (0, 0).
    if (rawX == 0u && rawY == 0u) {
      return {0, 0};
    }
    auto axis = [](uint8_t raw) -> std::int8_t {
      const int centered = static_cast<int>(raw) - 128;
      if (std::abs(centered) < 14) return 0;
      return static_cast<std::int8_t>(std::clamp(centered, -127, 127));
    };
    return {axis(rawX), axis(rawY)};
  };
  const auto [dsuLeftX, dsuLeftY] = decodeStickPair(lsx, lsy);
  const auto [dsuRightX, dsuRightY] = decodeStickPair(rsx, rsy);

  // Physical stick takes priority if deflected; otherwise an actively deflected DSU stick overrides tilt.
  if (std::abs(static_cast<int>(state.leftStickX)) < 12) {
    if (std::abs(static_cast<int>(dsuLeftX)) >= 24) {
      state.leftStickX = dsuLeftX;
    } else {
      const float safeSteer = std::isfinite(sample.steer) ? std::clamp(sample.steer, -1.0f, 1.0f) : 0.0f;
      const long scaled = std::lround(safeSteer * 127.0f);
      state.leftStickX = static_cast<std::int8_t>(std::clamp<long>(scaled, -127, 127));
    }
  }
  if (std::abs(static_cast<int>(state.leftStickY)) < 12 && dsuLeftY != 0) {
    state.leftStickY = dsuLeftY;
  }
  if (std::abs(static_cast<int>(state.rightStickX)) < 12 && dsuRightX != 0) {
    state.rightStickX = dsuRightX;
  }
  if (std::abs(static_cast<int>(state.rightStickY)) < 12 && dsuRightY != 0) {
    state.rightStickY = dsuRightY;
  }
  return YES;
}

@end
