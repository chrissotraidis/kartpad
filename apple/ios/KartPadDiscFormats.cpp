#include <algorithm>
#include <array>
#include <cstddef>
#include <cstring>
#include <limits>
#include <string>
#include <utility>
#include <vector>

#include "Common/Crypto/AES.h"
#include "Common/Swap.h"
#include "Core/IOS/ES/Formats.h"

namespace IOS::ES {

namespace {

// KartPad does not ship console keys. The user's own Wii common key is loaded
// at import time by KartPadDiscExtractor and handed in here.
std::array<u8, 16> g_userCommonKey{};
bool g_hasUserCommonKey = false;

size_t SignatureSize(SignatureType type) {
  switch (type) {
    case SignatureType::RSA4096: return sizeof(SignatureRSA4096);
    case SignatureType::RSA2048: return sizeof(SignatureRSA2048);
    case SignatureType::ECC: return sizeof(SignatureECC);
    default: return 0;
  }
}

}  // namespace

SignedBlobReader::SignedBlobReader(std::vector<u8> bytes)
    : m_bytes(std::move(bytes)) {}

const std::vector<u8>& SignedBlobReader::GetBytes() const { return m_bytes; }

SignatureType SignedBlobReader::GetSignatureType() const {
  if (m_bytes.size() < sizeof(SignatureType)) return static_cast<SignatureType>(0);
  return static_cast<SignatureType>(Common::swap32(m_bytes.data()));
}

size_t SignedBlobReader::GetSignatureSize() const {
  return SignatureSize(GetSignatureType());
}

bool SignedBlobReader::IsSignatureValid() const {
  const size_t size = GetSignatureSize();
  return size != 0 && m_bytes.size() >= size;
}

bool IsValidTMDSize(size_t size) {
  return size >= sizeof(TMDHeader) && size <= MAX_TMD_SIZE;
}

TMDReader::TMDReader(std::vector<u8> bytes)
    : SignedBlobReader(std::move(bytes)) {}

namespace {
bool HasBytesAt(const std::vector<u8>& bytes, size_t offset, size_t count) {
  return offset <= bytes.size() && count <= bytes.size() - offset;
}
}  // namespace

u16 TMDReader::GetBootIndex() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, boot_index), sizeof(u16))
             ? Common::swap16(m_bytes.data() + offsetof(TMDHeader, boot_index))
             : 0;
}

u64 TMDReader::GetIOSId() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, ios_id), sizeof(u64))
             ? Common::swap64(m_bytes.data() + offsetof(TMDHeader, ios_id))
             : 0;
}

u64 TMDReader::GetTitleId() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, title_id), sizeof(u64))
             ? Common::swap64(m_bytes.data() + offsetof(TMDHeader, title_id))
             : 0;
}

u32 TMDReader::GetTitleFlags() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, title_flags), sizeof(u32))
             ? Common::swap32(m_bytes.data() + offsetof(TMDHeader, title_flags))
             : 0;
}

u16 TMDReader::GetTitleVersion() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, title_version), sizeof(u16))
             ? Common::swap16(m_bytes.data() + offsetof(TMDHeader, title_version))
             : 0;
}

u16 TMDReader::GetGroupId() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, group_id), sizeof(u16))
             ? Common::swap16(m_bytes.data() + offsetof(TMDHeader, group_id))
             : 0;
}

DiscIO::Region TMDReader::GetRegion() const {
  return DiscIO::Region::Unknown;
}

u16 TMDReader::GetNumContents() const {
  return HasBytesAt(m_bytes, offsetof(TMDHeader, num_contents), sizeof(u16))
             ? Common::swap16(m_bytes.data() + offsetof(TMDHeader, num_contents))
             : 0;
}

bool TMDReader::IsValid() const {
  if (!IsSignatureValid() || m_bytes.size() < sizeof(TMDHeader)) return false;
  return m_bytes.size() >=
      sizeof(TMDHeader) + static_cast<size_t>(GetNumContents()) * sizeof(Content);
}

bool TMDReader::GetContent(u16 index, Content* content) const {
  if (content == nullptr || !IsValid() || index >= GetNumContents()) return false;
  const u8* base = m_bytes.data() + sizeof(TMDHeader) + index * sizeof(Content);
  content->id = Common::swap32(base + offsetof(Content, id));
  content->index = Common::swap16(base + offsetof(Content, index));
  content->type = Common::swap16(base + offsetof(Content, type));
  content->size = Common::swap64(base + offsetof(Content, size));
  std::copy_n(base + offsetof(Content, sha1), content->sha1.size(),
              content->sha1.begin());
  return true;
}

std::vector<Content> TMDReader::GetContents() const {
  std::vector<Content> contents(IsValid() ? GetNumContents() : 0);
  for (size_t i = 0; i < contents.size(); ++i)
    GetContent(static_cast<u16>(i), &contents[i]);
  return contents;
}

TicketReader::TicketReader(std::vector<u8> bytes)
    : SignedBlobReader(std::move(bytes)) {}

u8 TicketReader::GetVersion() const {
  return m_bytes.size() > offsetof(Ticket, version)
             ? m_bytes[offsetof(Ticket, version)]
             : 0xff;
}

bool TicketReader::IsV1Ticket() const { return GetVersion() == 1; }

u32 TicketReader::GetTicketSize() const {
  if (!IsV1Ticket()) return sizeof(Ticket);
  const size_t offset = sizeof(Ticket) + offsetof(V1TicketHeader, v1_ticket_size);
  if (!HasBytesAt(m_bytes, offset, sizeof(u32))) return 0;
  const uint64_t total =
      static_cast<uint64_t>(Common::swap32(m_bytes.data() + offset)) + sizeof(Ticket);
  if (total > std::numeric_limits<u32>::max() || total < sizeof(Ticket) + sizeof(V1TicketHeader)) {
    return 0;
  }
  return static_cast<u32>(total);
}

size_t TicketReader::GetNumberOfTickets() const {
  const u32 size = GetTicketSize();
  if (size == 0) return 0;
  return IsV1Ticket() ? (m_bytes.size() == size ? 1 : 0) : m_bytes.size() / size;
}

bool TicketReader::IsValid() const {
  if (!IsSignatureValid() || m_bytes.empty()) return false;
  const u32 size = GetTicketSize();
  return size != 0 && (IsV1Ticket() ? m_bytes.size() == size
                                    : m_bytes.size() % size == 0);
}

u64 TicketReader::GetTitleId() const {
  return HasBytesAt(m_bytes, offsetof(Ticket, title_id), sizeof(u64))
             ? Common::swap64(m_bytes.data() + offsetof(Ticket, title_id))
             : 0;
}

u8 TicketReader::GetCommonKeyIndex() const {
  return HasBytesAt(m_bytes, offsetof(Ticket, common_key_index), sizeof(u8))
             ? m_bytes[offsetof(Ticket, common_key_index)]
             : 0xff;
}

std::array<u8, 16> TicketReader::GetTitleKey() const {
  // Only the retail common key (index 0) is supported; KartPad accepts PAL
  // RMCP01 discs only.
  if (!g_hasUserCommonKey || GetCommonKeyIndex() != 0 ||
      !HasBytesAt(m_bytes, offsetof(Ticket, title_id), sizeof(Ticket::title_id)) ||
      !HasBytesAt(m_bytes, offsetof(Ticket, title_key), 16)) {
    return {};
  }
  const std::array<u8, 16>& commonKey = g_userCommonKey;
  std::array<u8, 16> iv{};
  std::copy_n(m_bytes.data() + offsetof(Ticket, title_id), sizeof(Ticket::title_id),
              iv.begin());
  std::array<u8, 16> titleKey{};
  auto aes = Common::AES::CreateContextDecrypt(commonKey.data());
  if (aes != nullptr) {
    aes->Crypt(iv.data(), m_bytes.data() + offsetof(Ticket, title_key),
               titleKey.data(), titleKey.size());
  }
  return titleKey;
}

void KartPadSetUserCommonKey(const std::array<u8, 16>& key) {
  g_userCommonKey = key;
  g_hasUserCommonKey = true;
}

}  // namespace IOS::ES
