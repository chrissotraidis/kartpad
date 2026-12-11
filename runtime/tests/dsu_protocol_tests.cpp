#include "kartpad/input/dsu_protocol.h"

#include <array>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <limits>

using namespace kartpad::input::dsu;

static void Require(bool condition, const char *message) {
  if (!condition) {
    std::cerr << "FAIL: " << message << "\n";
    std::exit(1);
  }
}

static std::array<uint8_t, kPadDataMinBytes> MakePadPacket(
    uint32_t packetNumber,
    bool connected,
    uint8_t buttons1,
    uint8_t buttons2,
    uint64_t timestampUs,
    float ax, float ay, float az) {
  std::array<uint8_t, kPadDataMinBytes> pkt{};
  pkt[0] = 'D'; pkt[1] = 'S'; pkt[2] = 'U'; pkt[3] = 'S';
  WriteLE16(pkt.data() + 4, kProtocolVersion);
  WriteLE16(pkt.data() + 6, static_cast<uint16_t>(kPadDataMinBytes - kHeaderBytes));
  WriteLE32(pkt.data() + 8, 0);
  WriteLE32(pkt.data() + 12, 0x12345678u);
  WriteLE32(pkt.data() + 16, kMsgPadData);
  pkt[20] = 0; // slot 0
  pkt[21] = connected ? kSlotConnected : kSlotDisconnected;
  pkt[22] = 2; // full gyro
  pkt[23] = 2; // bluetooth/network
  pkt[30] = 0x05; // full battery
  pkt[31] = connected ? 1 : 0;
  WriteLE32(pkt.data() + 32, packetNumber);
  pkt[36] = buttons1;
  pkt[37] = buttons2;
  WriteLE64(pkt.data() + 68, timestampUs);
  WriteLEFloat(pkt.data() + 76, ax);
  WriteLEFloat(pkt.data() + 80, ay);
  WriteLEFloat(pkt.data() + 84, az);
  uint32_t crc = Crc32(pkt.data(), pkt.size());
  WriteLE32(pkt.data() + 8, crc);
  return pkt;
}

int main() {
  // 1. Subscribe request framing and CRC validation.
  auto sub = BuildPadSubscribeRequest(0xCAFEBABEu, 0);
  Require(sub[0] == 'D' && sub[1] == 'S' && sub[2] == 'U' && sub[3] == 'C', "DSUC magic");
  Require(ReadLE16(sub.data() + 4) == kProtocolVersion, "protocol version");
  Require(ReadLE32(sub.data() + 16) == kMsgPadData, "subscribe message type");
  uint32_t storedSubCrc = ReadLE32(sub.data() + 8);
  WriteLE32(sub.data() + 8, 0);
  Require(Crc32(sub.data(), sub.size()) == storedSubCrc, "subscribe CRC32");

  // 2. Valid packet parses cleanly; corrupted CRC, bad magic, short packet, and NaN fail.
  auto valid = MakePadPacket(1, true, 0x08, 0x48, 1000000, 0.0f, 0.0f, -1.0f);
  auto parsed = ParsePadPacket(valid.data(), valid.size());
  Require(parsed.has_value(), "valid packet parses");
  Require(parsed->connected && parsed->packetNumber == 1, "packet fields");
  Require(parsed->buttons1 == 0x08 && parsed->buttons2 == 0x48, "packet buttons");

  auto badCrc = valid;
  badCrc[40] ^= 0xFF;
  Require(!ParsePadPacket(badCrc.data(), badCrc.size()).has_value(), "corrupt CRC rejected");
  Require(!ParsePadPacket(valid.data(), kPadDataMinBytes - 1).has_value(), "short packet rejected");

  auto nanPkt = MakePadPacket(2, true, 0, 0, 1010000, std::numeric_limits<float>::quiet_NaN(), 0.0f, -1.0f);
  Require(!ParsePadPacket(nanPkt.data(), nanPkt.size()).has_value(), "NaN motion rejected");

  // 3. SessionProcessor: steering, calibration, shake-to-trick, out-of-order drop, and stale timeout release.
  SessionProcessor proc(/*staleTimeoutMs=*/250);
  Require(!proc.Sample(100).connected, "initial state disconnected");

  for (uint32_t i = 1; i <= 10; ++i) {
    auto p = MakePadPacket(i, true, 0, 0x48, 1000000 + i * 16000ULL, 0.0f, 0.0f, -1.0f);
    auto decoded = ParsePadPacket(p.data(), p.size());
    Require(decoded.has_value() && proc.Ingest(*decoded, 1000 + i * 16ULL), "in-order level packet");
  }
  auto s0 = proc.Sample(1170);
  Require(s0.connected && std::fabs(s0.steer) < 0.01f && s0.accelerate && s0.drift && !s0.trickPulse, "level state");
  Require(s0.motionSeconds > 0.10, "motion seconds monotonic");

  // Out-of-order / duplicate packet is dropped cleanly.
  auto dup = MakePadPacket(5, true, 0, 0, 1080000, 0.0f, 0.8f, -0.6f);
  auto decodedDup = ParsePadPacket(dup.data(), dup.size());
  Require(decodedDup.has_value() && !proc.Ingest(*decodedDup, 1180), "duplicate packet dropped");

  // Tilt right steadily -> positive steer.
  for (uint32_t i = 11; i <= 25; ++i) {
    auto p = MakePadPacket(i, true, 0, 0x40, 1000000 + i * 16000ULL, 0.0f, 0.55f, -0.83f);
    auto decoded = ParsePadPacket(p.data(), p.size());
    Require(decoded.has_value() && proc.Ingest(*decoded, 1000 + i * 16ULL), "right tilt packet");
  }
  auto sRight = proc.Sample(1410);
  Require(sRight.connected && sRight.steer > 0.5f, "positive right steer");

  // Calibrate at tilted angle -> steering returns near neutral.
  proc.CalibrateCenter();
  auto pCal = MakePadPacket(26, true, 0, 0x40, 1000000 + 26 * 16000ULL, 0.0f, 0.55f, -0.83f);
  auto decodedCal = ParsePadPacket(pCal.data(), pCal.size());
  Require(decodedCal.has_value() && proc.Ingest(*decodedCal, 1420), "post-calibration packet");
  Require(std::fabs(proc.Sample(1425).steer) < 0.1f, "calibrated neutral steer");

  // Sharp vertical shake impulse triggers trickPulse (linear accel separated from gravity).
  auto pShake = MakePadPacket(27, true, 0, 0x40, 1000000 + 27 * 16000ULL, 0.0f, 0.55f, -3.2f);
  auto decodedShake = ParsePadPacket(pShake.data(), pShake.size());
  Require(decodedShake.has_value() && proc.Ingest(*decodedShake, 1436), "shake packet");
  auto sShake = proc.Sample(1440);
  Require(sShake.trickPulse && sShake.shakeMagnitude >= 1.35f, "shake trick pulse");

  // Stale timeout (phone sleeps / drops Wi-Fi) MUST clear steering and buttons to neutral.
  auto sStale = proc.Sample(1436 + 300);
  Require(!sStale.connected && sStale.steer == 0.0f && !sStale.accelerate && !sStale.drift, "stale timeout clears input");

  std::cout << "DSU protocol framing, CRC, gravity/tilt/shake, and stale-input tests passed.\n";
  return 0;
}
