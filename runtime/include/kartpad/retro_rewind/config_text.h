#pragma once

#include "kartpad/ghost/retro_catalog.h"
#include <fstream>

namespace kartpad::retro_rewind {
inline constexpr size_t MaxConfigTextBytes = 1024 * 1024;
namespace config_text {
using ghost::retro::detail::Bytes;
using ghost::retro::detail::Check;
using ghost::retro::detail::Config;

// Message offsets may move when a name gets longer. Bound each string by the
// next offset and keep the original formatting commands, including embedded NULs.
inline std::vector<uint8_t> Controls(Bytes text) {
    std::vector<uint8_t> controls;
    for (size_t pos = 0;;) {
        uint16_t ch = text.U16(pos);
        pos += 2;
        if (ch == 0) {
            Check(std::all_of(text.data.begin() + pos, text.data.end(), [](uint8_t x) { return x == 0; }),
                  "Unexpected bytes after Retro text");
            return controls;
        }
        if (ch == 0x1a) {
            size_t length = text.At(pos, 1)[0];
            Check(length >= 4 && length % 2 == 0, "Invalid Retro text control");
            auto command = text.At(pos - 2, length);
            controls.insert(controls.end(), command.begin(), command.end());
            pos += length - 2;
        } else if (ch >= 0xd800 && ch <= 0xdbff) {
            uint16_t low = text.U16(pos);
            Check(low >= 0xdc00 && low <= 0xdfff, "Invalid Retro text surrogate");
            pos += 2;
        } else {
            Check(ch < 0xdc00 || ch > 0xdfff, "Invalid Retro text surrogate");
        }
    }
}

// Allow only text and the lengths/offsets needed to locate it. Everything
// outside DAT1, including the track table, message IDs and trailing FILE list,
// must still match this exact installed config.
inline void CheckText(Bytes base, Bytes edit) {
    const Config original(base), changed(edit);
    const auto& a = original.bmg;
    const auto& b = changed.bmg;
    size_t start = base.U32(16);
    auto same = [](auto x, auto y) { return std::equal(x.begin(), x.end(), y.begin(), y.end()); };
    Check(original.root == "/RetroRewind6" && base.U32(start + 12) == 3 &&
          base.Is(start + 32, "INF1") && base.Is(start + 32 + a.info.data.size(), "DAT1") &&
          same(base.At(0, start + 8), edit.At(0, start + 8)) &&
          edit.Is(start + 32 + a.info.data.size(), "DAT1") &&
          same(base.At(start + 12, 36), edit.At(start + 12, 36)), "Incompatible Retro config");
    size_t count = a.messages.size();
    size_t end = 16 + count * 8;
    Check(same(a.info.data.subspan(end), b.info.data.subspan(end)) &&
          same(base.data.subspan(start + 32 + a.info.data.size() + a.strings.data.size()),
               edit.data.subspan(start + 32 + b.info.data.size() + b.strings.data.size())),
          "Changed Retro message table or file list");
    for (const auto* messages : {&a, &b}) {
        Check(messages->stringOffsets.front() == 2 && messages->strings.U16(8) == 0 &&
              std::adjacent_find(messages->stringOffsets.begin(), messages->stringOffsets.end()) ==
                  messages->stringOffsets.end(), "Invalid Retro text offsets");
    }
    auto commands = [](const auto& messages, size_t entry) {
        size_t offset = messages.info.U32(entry);
        size_t next = *std::upper_bound(messages.stringOffsets.begin(), messages.stringOffsets.end(), offset);
        return Controls({messages.strings.At(8 + offset, next - offset)});
    };
    for (size_t entry = 16; entry < end; entry += 8) {
        Check(a.info.U32(entry + 4) == b.info.U32(entry + 4) && commands(a, entry) == commands(b, entry),
              "Changed Retro message attributes or formatting");
    }
}
} // namespace config_text

inline bool IsConfigTextOverride(const std::string& installed, const std::string& staged) {
    auto read = [](const std::string& path) {
        std::ifstream stream(path, std::ios::binary | std::ios::ate);
        auto size = stream.tellg();
        config_text::Check(size > 0 && size <= std::streamoff(MaxConfigTextBytes), "Invalid Retro config size");
        std::vector<uint8_t> bytes(static_cast<size_t>(size));
        stream.seekg(0);
        config_text::Check(bool(stream.read(reinterpret_cast<char*>(bytes.data()), size)), "Unreadable Retro config");
        return bytes;
    };
    try {
        auto base = read(installed), edit = read(staged);
        config_text::CheckText({base}, {edit});
        return true;
    } catch (const std::runtime_error&) {
        return false;
    }
}
} // namespace kartpad::retro_rewind
