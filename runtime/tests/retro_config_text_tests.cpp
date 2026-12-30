#include "kartpad/retro_rewind/config_text.h"
#include "retro_catalog_fixture.h"
#include <cassert>
#include <filesystem>
#include <fstream>

int main(int argc, char** argv) {
    using namespace retro_fixture;
    assert(argc == 2);
    const auto root = std::filesystem::path(argv[1]);
    const auto base = root / "original.pul", edited = root / "edited.pul";
    auto write = [](const auto& path, const Bytes& data) {
        std::ofstream file(path, std::ios::binary);
        file.write(reinterpret_cast<const char*>(data.data()), data.size());
        assert(file);
    };
    auto make = [](const std::string& label) {
        auto bytes = MakeConfig({{0, 1, label, {}}, {1, 2, "B", {}}, {2, 3, "C", {}}, {3, 4, "D", {}}});
        bytes.insert(bytes.end(), {'F', 'I', 'L', 'E'});
        return bytes;
    };
    auto original = make("First");
    write(base, original);
    auto good = make("A longer course name");
    auto accepted = [&](const Bytes& data) {
        write(edited, data);
        return kartpad::retro_rewind::IsConfigTextOverride(base, edited);
    };
    assert(!accepted({}));
    assert(!accepted({'P', 'U', 'L', 'S'}));
    assert(accepted(make("X")));
    auto u32 = [&](size_t pos) { return kartpad::ghost::retro::detail::Bytes{good}.U32(pos); };
    size_t info = u32(16) + 32, dat = info + u32(info + 4), mid = dat + u32(dat + 4);
    // Header, course CRC, message offset, attributes, control, terminator, ID and trailing files.
    for (size_t pos : std::vector<size_t>{0, 7, 16, u32(12) + 32, info + 19, info + 20, dat + 12,
                                         dat + 8 + u32(info + 24) - 1, mid + 16, good.size() - 1}) {
        auto bad = good;
        bad.at(pos) ^= 1;
        assert(!accepted(bad));
    }
    auto broken = good;
    U16(broken, dat + 18, 0xd800);
    assert(!accepted(broken));
    broken = good;
    U32(broken, info + 16, 0xfffffffe);
    assert(!accepted(broken));
    broken = good;
    broken.push_back(0);
    assert(!accepted(broken));
    assert(accepted(good));
}
