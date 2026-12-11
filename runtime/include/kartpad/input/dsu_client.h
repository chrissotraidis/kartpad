#pragma once

#include "kartpad/input/dsu_protocol.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <array>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <string>

namespace kartpad::input::dsu {

// Non-blocking POSIX UDP client for Cemuhook / DSU servers (Issue #91).
// Polls incoming DSUS pad packets without blocking the render/game loop, renews
// DSUC subscriptions periodically, and delegates packet parsing, motion
// filtering, and stale-timeout neutralization to SessionProcessor.
class UdpClient {
 public:
  explicit UdpClient(uint64_t staleTimeoutMs = 250, uint64_t renewIntervalMs = 1000)
      : renewIntervalMs_(renewIntervalMs), processor_(staleTimeoutMs) {}

  ~UdpClient() { Close(); }

  UdpClient(const UdpClient &) = delete;
  UdpClient &operator=(const UdpClient &) = delete;

  bool Open(const std::string &ipv4Host, uint16_t port = kDefaultPort, uint8_t slot = 0,
            uint32_t clientId = 0x4B504431u) {
    Close();
    in_addr addr{};
    if (::inet_pton(AF_INET, ipv4Host.c_str(), &addr) != 1 || port == 0) {
      return false;
    }
    int fd = ::socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
      return false;
    }
    int flags = ::fcntl(fd, F_GETFL, 0);
    if (flags < 0 || ::fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) {
      ::close(fd);
      return false;
    }
    sockaddr_in local{};
    local.sin_family = AF_INET;
    local.sin_addr.s_addr = htonl(INADDR_ANY);
    local.sin_port = 0;
    if (::bind(fd, reinterpret_cast<const sockaddr *>(&local), sizeof(local)) < 0) {
      ::close(fd);
      return false;
    }

    fd_ = fd;
    remote_ = {};
    remote_.sin_family = AF_INET;
    remote_.sin_addr = addr;
    remote_.sin_port = htons(port);
    slot_ = static_cast<uint8_t>(slot & 0x03u);
    clientId_ = clientId;
    lastSubscribeMs_ = 0;
    packetsReceived_ = 0;
    subscribesSent_ = 0;
    return true;
  }

  void Close() {
    if (fd_ >= 0) {
      ::close(fd_);
      fd_ = -1;
    }
    lastSubscribeMs_ = 0;
  }

  bool IsOpen() const { return fd_ >= 0; }

  uint16_t LocalPort() const {
    if (fd_ < 0) return 0;
    sockaddr_in local{};
    socklen_t len = sizeof(local);
    if (::getsockname(fd_, reinterpret_cast<sockaddr *>(&local), &len) != 0) return 0;
    return ntohs(local.sin_port);
  }

  // Non-blocking pump: sends/renews DSUC subscription if due and drains all queued
  // UDP datagrams into SessionProcessor. Returns current normalized racing state.
  RacingState Poll(uint64_t nowMs) {
    if (fd_ < 0) {
      return processor_.Sample(nowMs);
    }
    if (lastSubscribeMs_ == 0 || (nowMs >= lastSubscribeMs_ && nowMs - lastSubscribeMs_ >= renewIntervalMs_)) {
      auto req = BuildPadSubscribeRequest(clientId_, slot_);
      ssize_t sent = ::sendto(fd_, req.data(), req.size(), 0,
                              reinterpret_cast<const sockaddr *>(&remote_), sizeof(remote_));
      if (sent == static_cast<ssize_t>(req.size())) {
        lastSubscribeMs_ = nowMs;
        subscribesSent_ += 1;
      }
    }

    std::array<uint8_t, 512> buffer{};
    for (int limit = 0; limit < 32; ++limit) {
      sockaddr_in from{};
      socklen_t fromLen = sizeof(from);
      ssize_t n = ::recvfrom(fd_, buffer.data(), buffer.size(), 0,
                             reinterpret_cast<sockaddr *>(&from), &fromLen);
      if (n <= 0) {
        break;
      }
      if (from.sin_addr.s_addr != remote_.sin_addr.s_addr || from.sin_port != remote_.sin_port) {
        continue;
      }
      auto parsed = ParsePadPacket(buffer.data(), static_cast<size_t>(n));
      if (!parsed.has_value() || parsed->slot != slot_) {
        continue;
      }
      if (processor_.Ingest(*parsed, nowMs)) {
        packetsReceived_ += 1;
      }
    }
    return processor_.Sample(nowMs);
  }

  void CalibrateCenter() { processor_.CalibrateCenter(); }
  void SetSensitivity(float sensitivity) { processor_.SetSensitivity(sensitivity); }
  void SetInverted(bool inverted) { processor_.SetInverted(inverted); }
  void Reset() { processor_.Reset(); }
  uint64_t PacketsReceived() const { return packetsReceived_; }
  uint64_t SubscribesSent() const { return subscribesSent_; }

 private:
  int fd_ = -1;
  sockaddr_in remote_{};
  uint8_t slot_ = 0;
  uint32_t clientId_ = 0;
  uint64_t renewIntervalMs_ = 1000;
  uint64_t lastSubscribeMs_ = 0;
  uint64_t packetsReceived_ = 0;
  uint64_t subscribesSent_ = 0;
  SessionProcessor processor_;
};

} // namespace kartpad::input::dsu
