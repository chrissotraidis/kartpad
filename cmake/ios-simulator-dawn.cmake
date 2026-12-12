# Both the Simulator app and the standalone runtime use this local archive.
# FetchContent uses the first declaration for a dependency. Bind the checked
# archive here before Aurora supplies the historical default for this target.
string(REGEX REPLACE "^file://" "" archive "${AURORA_DAWN_PACKAGE_URL}")
file(SHA256 "${archive}" digest)
set(known_digests
    feb5c4e07da90c47d2f279bf83c43bc67db01dac1138cb9af8ea9b5b50c67fbf
    33a1aabdcef6f74ea5a59f6e8067e0d45d3cd9943272c86b1f29798f2c4d8dfc) # Xcode 27.2
if(NOT digest IN_LIST known_digests)
    message(FATAL_ERROR "Unrecognized iOS Simulator Dawn archive: ${digest}")
endif()
include(FetchContent)
FetchContent_Declare(dawn_prebuilt URL "${AURORA_DAWN_PACKAGE_URL}"
    URL_HASH "SHA256=${digest}" DOWNLOAD_EXTRACT_TIMESTAMP FALSE)
