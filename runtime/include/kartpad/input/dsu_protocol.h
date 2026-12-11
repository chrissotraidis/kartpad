#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <optional>
#include <vector>

namespace kartpad::input::dsu {

// Cemuhook / DSU UDP protocol constants (Issue #91).
inline constexpr uint16_t kDefaultPort = 26760;
inline constexpr uint16_t kProtocolVersion = 1001;
inline constexpr uint32_t kMsgVersion = 0x00100000u;
inline constexpr uint32_t kMsgListPorts = 0x00100001u;
inline constexpr uint32_t kMsgPadData = 0x00100002u;
inline constexpr size_t kHeaderBytes = 16;
inline constexpr size_t kPadDataMinBytes = 100;
inline constexpr uint8_t kSlotDisconnected = 0;
inline constexpr uint8_t kSlotReserved = 1;
inline constexpr uint8_t kSlotConnected = 2;

inline uint32_t Crc32(const uint8_t *data, size_t length) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < length; ++i) {
    crc ^= data[i];
    for (int bit = 0; bit < 8; ++bit) {
      crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
    }
  }
  return ~crc;
}

inline uint16_t ReadLE16(const uint8_t *p) {
  return static_cast<uint16_t>(p[0] | (static_cast<uint16_t>(p[1]) << 8));
}

inline uint32_t ReadLE32(const uint8_t *p) {
  return static_cast<uint32_t>(p[0]) |
         (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) |
         (static_cast<uint32_t>(p[3]) << 24);
}

inline uint64_t ReadLE64(const uint8_t *p) {
  return static_cast<uint64_t>(ReadLE32(p)) |
         (static_cast<uint64_t>(ReadLE32(p + 4)) << 32);
}

inline float ReadLEFloat(const uint8_t *p) {
  uint32_t bits = ReadLE32(p);
  float value = 0.0f;
  std::memcpy(&value, &bits, sizeof(float));
  return value;
}

inline void WriteLE16(uint8_t *p, uint16_t v) {
  p[0] = static_cast<uint8_t>(v & 0xFFu);
  p[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
}

inline void WriteLE32(uint8_t *p, uint32_t v) {
  p[0] = static_cast<uint8_t>(v & 0xFFu);
  p[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
  p[2] = static_cast<uint8_t>((v >> 16) & 0xFFu);
  p[3] = static_cast<uint8_t>((v >> 24) & 0xFFu);
}

inline void WriteLE64(uint8_t *p, uint64_t v) {
  WriteLE32(p, static_cast<uint32_t>(v & 0xFFFFFFFFu));
  WriteLE32(p + 4, static_cast<uint32_t>((v >> 32) & 0xFFFFFFFFu));
}

inline void WriteLEFloat(uint8_t *p, float v) {
  uint32_t bits = 0;
  std::memcpy(&bits, &v, sizeof(float));
  WriteLE32(p, bits);
}

// Build a DSUC subscribe request for slot (0..3) with valid IEEE CRC32.
inline std::array<uint8_t, 28> BuildPadSubscribeRequest(uint32_t clientId, uint8_t slot) {
  std::array<uint8_t, 28> pkt{};
  pkt[0] = 'D'; pkt[1] = 'S'; pkt[2] = 'U'; pkt[3] = 'C';
  WriteLE16(pkt.data() + 4, kProtocolVersion);
  WriteLE16(pkt.data() + 6, 12); // payload length after 16-byte header
  WriteLE32(pkt.data() + 8, 0);  // CRC placeholder
  WriteLE32(pkt.data() + 12, clientId);
  WriteLE32(pkt.data() + 16, kMsgPadData);
  pkt[20] = 0x01; // register by slot index
  pkt[21] = static_cast<uint8_t>(slot & 0x03u);
  // bytes 22..27: zero MAC (unused when flags == 0x01)
  uint32_t crc = Crc32(pkt.data(), pkt.size());
  WriteLE32(pkt.data() + 8, crc);
  return pkt;
}

struct PadPacket {
  uint32_t serverId = 0;
  uint8_t slot = 0;
  uint8_t slotState = kSlotDisconnected;
  uint8_t deviceModel = 0;
  uint8_t connectionType = 0;
  std::array<uint8_t, 6> mac{};
  uint8_t battery = 0;
  bool connected = false;
  uint32_t packetNumber = 0;
  uint8_t buttons1 = 0; // Share/L3/R3/Options/D-Pad
  uint8_t buttons2 = 0; // L2/R2/L1/R1/Triangle/Circle/Cross/Square
  uint8_t homeButton = 0;
  uint8_t touchButton = 0;
  uint8_t leftStickX = 128;
  uint8_t leftStickY = 128;
  uint8_t rightStickX = 128;
  uint8_t rightStickY = 128;
  uint8_t dpadLeft = 0;
  uint8_t dpadDown = 0;
  uint8_t dpadRight = 0;
  uint8_t dpadUp = 0;
  uint8_t squareAnalog = 0;
  uint8_t crossAnalog = 0;
  uint8_t circleAnalog = 0;
  uint8_t triangleAnalog = 0;
  uint8_t r1Analog = 0;
  uint8_t l1Analog = 0;
  uint8_t r2Analog = 0;
  uint8_t l2Analog = 0;
  uint64_t motionTimestampUs = 0;
  float accelX = 0.0f; // in g
  float accelY = 0.0f;
  float accelZ = 0.0f;
  float gyroPitch = 0.0f; // deg/s
  float gyroYaw = 0.0f;
  float gyroRoll = 0.0f;
};

// Parse and validate a DSUS 0x100002 pad data packet. Rejects bad magic, version,
// length, CRC32, and non-finite motion values.
inline std::optional<PadPacket> ParsePadPacket(const uint8_t *data, size_t size) {
  if (data == nullptr || size < kPadDataMinBytes) return std::nullopt;
  if (data[0] != 'D' || data[1] != 'S' || data[2] != 'U' || data[3] != 'S') return std::nullopt;
  if (ReadLE16(data + 4) != kProtocolVersion) return std::nullopt;
  uint16_t payloadLen = ReadLE16(data + 6);
  size_t totalLen = kHeaderBytes + static_cast<size_t>(payloadLen);
  if (totalLen < kPadDataMinBytes || totalLen > size) return std::nullopt;

  uint32_t expectedCrc = ReadLE32(data + 8);
  std::vector<uint8_t> copy(data, data + totalLen);
  WriteLE32(copy.data() + 8, 0);
  if (Crc32(copy.data(), copy.size()) != expectedCrc) return std::nullopt;

  if (ReadLE32(data + 16) != kMsgPadData) return std::nullopt;

  PadPacket out;
  out.serverId = ReadLE32(data + 12);
  out.slot = data[20];
  if (out.slot > 3) return std::nullopt;
  out.slotState = data[21];
  out.deviceModel = data[22];
  out.connectionType = data[23];
  std::memcpy(out.mac.data(), data + 24, 6);
  out.battery = data[30];
  out.connected = (data[31] != 0) && (out.slotState == kSlotConnected);
  out.packetNumber = ReadLE32(data + 32);
  out.buttons1 = data[36];
  out.buttons2 = data[37];
  out.homeButton = data[38];
  out.touchButton = data[39];
  out.leftStickX = data[40];
  out.leftStickY = data[41];
  out.rightStickX = data[42];
  out.rightStickY = data[43];
  out.dpadLeft = data[44];
  out.dpadDown = data[45];
  out.dpadRight = data[46];
  out.dpadUp = data[47];
  out.squareAnalog = data[48];
  out.crossAnalog = data[49];
  out.circleAnalog = data[50];
  out.triangleAnalog = data[51];
  out.r1Analog = data[52];
  out.l1Analog = data[53];
  out.r2Analog = data[54];
  out.l2Analog = data[55];
  out.motionTimestampUs = ReadLE64(data + 68);
  out.accelX = ReadLEFloat(data + 76);
  out.accelY = ReadLEFloat(data + 80);
  out.accelZ = ReadLEFloat(data + 84);
  out.gyroPitch = ReadLEFloat(data + 88);
  out.gyroYaw = ReadLEFloat(data + 92);
  out.gyroRoll = ReadLEFloat(data + 96);

  const float motion[6] = {
      out.accelX, out.accelY, out.accelZ, out.gyroPitch, out.gyroYaw, out.gyroRoll};
  for (float v : motion) {
    if (!std::isfinite(v)) return std::nullopt;
  }
  return out;
}

// Racing-ready processed state derived from DSU packets with gravity separation,
// sideways tilt calibration, shake detection, and stale-input timeout release.
struct RacingState {
  bool connected = false;
  float steer = 0.0f;       // [-1, 1] calibrated tilt steering
  float shakeMagnitude = 0.0f; // gravity-removed linear accel magnitude (g)
  bool trickPulse = false;
  bool accelerate = false;  // Cross (2 on sideways phone)
  bool brake = false;       // Square / Circle
  bool drift = false;       // R1 / R2
  bool item = false;        // L1 / L2
  bool lookBack = false;    // Triangle
  bool pause = false;       // Options / Home
  double motionSeconds = 0.0;
};

class SessionProcessor {
 public:
  explicit SessionProcessor(uint64_t staleTimeoutMs = 500)
      : staleTimeoutMs_(staleTimeoutMs) {}

  void Reset() {
    hasPacket_ = false;
    lastPacketWallMs_ = 0;
    lastPacketNumber_ = 0;
    gravityInitialized_ = false;
    gravity_ = {0.0f, 0.0f, -1.0f};
    steerZeroOffset_ = 0.0f;
    lastTimestampUs_ = 0;
    motionSeconds_ = 0.0;
    state_ = {};
  }

  void CalibrateCenter() {
    if (gravityInitialized_) {
      steerZeroOffset_ = std::clamp(gravity_[1], -0.6f, 0.6f);
    }
  }

  void SetSensitivity(float sensitivity) {
    sensitivity_ = std::clamp(sensitivity, 0.5f, 2.5f);
  }

  void SetInverted(bool inverted) { inverted_ = inverted; }

  // Feed a validated packet received at monotonic wall time nowMs.
  // Returns true if accepted (in-order), false if stale/duplicate packet number.
  bool Ingest(const PadPacket &pkt, uint64_t nowMs) {
    if (hasPacket_ && pkt.packetNumber <= lastPacketNumber_ &&
        (lastPacketNumber_ - pkt.packetNumber) < 0x80000000u) {
      return false; // drop out-of-order or duplicate UDP datagram
    }
    hasPacket_ = true;
    lastPacketNumber_ = pkt.packetNumber;
    lastPacketWallMs_ = nowMs;

    if (!pkt.connected) {
      ClearInputs();
      return true;
    }

    // Monotonic microsecond -> seconds conversion with jump clamp.
    if (lastTimestampUs_ != 0 && pkt.motionTimestampUs > lastTimestampUs_) {
      uint64_t deltaUs = pkt.motionTimestampUs - lastTimestampUs_;
      if (deltaUs <= 500000u) {
        motionSeconds_ += static_cast<double>(deltaUs) * 1e-6;
      }
    }
    lastTimestampUs_ = pkt.motionTimestampUs;

    // Low-pass filter separates gravity from user linear acceleration (shake).
    constexpr float kAlpha = 0.8f;
    if (!gravityInitialized_) {
      gravity_ = {pkt.accelX, pkt.accelY, pkt.accelZ};
      gravityInitialized_ = true;
    } else {
      gravity_[0] = kAlpha * gravity_[0] + (1.0f - kAlpha) * pkt.accelX;
      gravity_[1] = kAlpha * gravity_[1] + (1.0f - kAlpha) * pkt.accelY;
      gravity_[2] = kAlpha * gravity_[2] + (1.0f - kAlpha) * pkt.accelZ;
    }

    const float linX = pkt.accelX - gravity_[0];
    const float linY = pkt.accelY - gravity_[1];
    const float linZ = pkt.accelZ - gravity_[2];
    const float linearMag = std::sqrt(linX * linX + linY * linY + linZ * linZ);

    // Sideways landscape phone steering along gravity Y component with deadzone.
    float rawSteer = (gravity_[1] - steerZeroOffset_) * (inverted_ ? -1.0f : 1.0f);
    constexpr float kDeadzone = 0.06f;
    float absRaw = std::fabs(rawSteer);
    float steer = 0.0f;
    if (absRaw > kDeadzone) {
      float normalized = (absRaw - kDeadzone) / (0.65f - kDeadzone);
      steer = std::clamp(normalized * sensitivity_, 0.0f, 1.0f) * (rawSteer < 0.0f ? -1.0f : 1.0f);
    }

    state_.connected = true;
    state_.steer = steer;
    state_.shakeMagnitude = linearMag;
    state_.trickPulse = linearMag >= 1.35f;
    state_.accelerate = (pkt.buttons2 & 0x40u) != 0;                // Cross
    state_.brake = (pkt.buttons2 & (0x80u | 0x20u)) != 0;           // Square / Circle
    state_.drift = (pkt.buttons2 & (0x08u | 0x02u)) != 0;           // R1 / R2
    state_.item = (pkt.buttons2 & (0x04u | 0x01u)) != 0;            // L1 / L2
    state_.lookBack = (pkt.buttons2 & 0x10u) != 0;                  // Triangle
    state_.pause = ((pkt.buttons1 & 0x08u) != 0) || pkt.homeButton != 0;
    state_.motionSeconds = motionSeconds_;
    return true;
  }

  // Must be polled every frame with current monotonic time so sleeping phones
  // or dropped Wi-Fi release every button and return steering to neutral.
  RacingState Sample(uint64_t nowMs) {
    if (!hasPacket_ || !state_.connected) {
      return {};
    }
    if (nowMs >= lastPacketWallMs_ && (nowMs - lastPacketWallMs_) > staleTimeoutMs_) {
      ClearInputs();
      return {};
    }
    return state_;
  }

 private:
  void ClearInputs() {
    state_ = {};
  }

  uint64_t staleTimeoutMs_ = 500;
  bool hasPacket_ = false;
  uint64_t lastPacketWallMs_ = 0;
  uint32_t lastPacketNumber_ = 0;
  bool gravityInitialized_ = false;
  std::array<float, 3> gravity_{0.0f, 0.0f, -1.0f};
  float steerZeroOffset_ = 0.0f;
  float sensitivity_ = 1.0f;
  bool inverted_ = false;
  uint64_t lastTimestampUs_ = 0;
  double motionSeconds_ = 0.0;
  RacingState state_{};
};

} // namespace kartpad::input::dsu
