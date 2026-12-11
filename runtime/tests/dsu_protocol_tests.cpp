#include "kartpad/input/dsu_protocol.h"
#include "kartpad/input/dsu_client.h"

#include <poll.h>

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

  // 4. Live non-blocking POSIX UDP loopback test (DSUC subscribe -> DSUS pad reply -> stale timeout).
  int serverFd = ::socket(AF_INET, SOCK_DGRAM, 0);
  Require(serverFd >= 0, "mock DSU UDP server socket");
  int sFlags = ::fcntl(serverFd, F_GETFL, 0);
  Require(sFlags >= 0 && ::fcntl(serverFd, F_SETFL, sFlags | O_NONBLOCK) == 0, "mock server nonblock");
  sockaddr_in srvAddr{};
  srvAddr.sin_family = AF_INET;
  srvAddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  srvAddr.sin_port = 0;
  Require(::bind(serverFd, reinterpret_cast<const sockaddr *>(&srvAddr), sizeof(srvAddr)) == 0, "mock server bind");
  socklen_t srvLen = sizeof(srvAddr);
  Require(::getsockname(serverFd, reinterpret_cast<sockaddr *>(&srvAddr), &srvLen) == 0, "mock server port");
  uint16_t serverPort = ntohs(srvAddr.sin_port);

  UdpClient client(/*staleTimeoutMs=*/200, /*renewIntervalMs=*/500);
  Require(!client.Open("not-an-ip", serverPort, 0), "invalid IPv4 rejected");
  Require(client.Open("127.0.0.1", serverPort, 0), "UDP client opens loopback");
  Require(client.IsOpen() && client.LocalPort() != 0, "UDP client bound");

  // First Poll sends DSUC subscribe packet.
  auto initial = client.Poll(1000);
  Require(!initial.connected && client.SubscribesSent() == 1, "initial subscribe sent");

  pollfd pfd{};
  pfd.fd = serverFd;
  pfd.events = POLLIN;
  Require(::poll(&pfd, 1, 200) > 0, "mock server poll readable");

  std::array<uint8_t, 64> rxBuf{};
  sockaddr_in clientAddr{};
  socklen_t clientLen = sizeof(clientAddr);
  ssize_t subLen = ::recvfrom(serverFd, rxBuf.data(), rxBuf.size(), 0,
                              reinterpret_cast<sockaddr *>(&clientAddr), &clientLen);
  Require(subLen == 28 && rxBuf[0] == 'D' && rxBuf[1] == 'S' && rxBuf[2] == 'U' && rxBuf[3] == 'C',
          "server received valid DSUC subscribe");

  // Server sends 12 tilt-right DSUS packets; client ingests them over real UDP.
  for (uint32_t i = 1; i <= 12; ++i) {
    auto reply = MakePadPacket(i, true, 0, 0x48, 2000000 + i * 16000ULL, 0.0f, 0.50f, -0.86f);
    ssize_t sent = ::sendto(serverFd, reply.data(), reply.size(), 0,
                            reinterpret_cast<const sockaddr *>(&clientAddr), clientLen);
    Require(sent == static_cast<ssize_t>(reply.size()), "server sent DSUS packet");
  }
  RacingState live{};
  for (int retry = 0; retry < 20 && client.PacketsReceived() < 12; ++retry) {
    ::poll(nullptr, 0, 5);
    live = client.Poll(1100);
  }
  Require(live.connected && client.PacketsReceived() == 12, "UDP client ingested 12 DSUS packets");
  Require(live.accelerate && live.drift && live.steer > 0.35f, "UDP live steer + buttons");

  // Subscription renewal fires after renewIntervalMs.
  auto afterRenew = client.Poll(1600);
  Require(client.SubscribesSent() == 2, "UDP client renewed subscription");
  Require(!afterRenew.connected && afterRenew.steer == 0.0f && !afterRenew.accelerate,
          "UDP stale timeout cleared state");

  client.Close();
  ::close(serverFd);

  std::cout << "DSU protocol + live POSIX UDP loopback client tests passed.\n";
  return 0;
}
