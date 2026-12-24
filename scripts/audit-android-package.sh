#!/usr/bin/env bash
set -euo pipefail

repo_root="$(git rev-parse --show-toplevel)"
release_version="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "${repo_root}/version.json" version)"
release_build="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "${repo_root}/version.json" build)"
# shellcheck source=android-toolchain-versions.sh
source "$repo_root/scripts/android-toolchain-versions.sh"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
apk="${1:-$repo_root/android/app/build/outputs/apk/debug/app-debug.apk}"
[[ -f "$apk" ]] || { echo "ERROR: APK does not exist: $apk" >&2; exit 1; }

aapt2="$sdk_root/build-tools/$KARTPAD_ANDROID_BUILD_TOOLS/aapt2"
zipalign="$sdk_root/build-tools/$KARTPAD_ANDROID_BUILD_TOOLS/zipalign"
case "$(uname -s)" in
  Darwin) ndk_host_tag="darwin-x86_64" ;;
  Linux) ndk_host_tag="linux-x86_64" ;;
  *) echo "ERROR: unsupported host OS for Android NDK tools: $(uname -s)" >&2; exit 1 ;;
esac
readelf="$sdk_root/ndk/$KARTPAD_ANDROID_NDK/toolchains/llvm/prebuilt/$ndk_host_tag/bin/llvm-readelf"
for tool in "$aapt2" "$zipalign" "$readelf"; do
  [[ -x "$tool" ]] || { echo "ERROR: missing audit tool: $tool" >&2; exit 1; }
done

badging="$("$aapt2" dump badging "$apk")"
expected_version_name="${KARTPAD_ANDROID_EXPECTED_VERSION_NAME:-${release_version}}"
if [[ -n "${KARTPAD_ANDROID_EXPECTED_VERSION_CODE:-}" ]]; then
  [[ "$badging" == *"versionCode='$KARTPAD_ANDROID_EXPECTED_VERSION_CODE'"* ]] || {
    echo "ERROR: APK version code does not match the requested code" >&2; exit 1;
  }
fi
if [[ "${KARTPAD_ANDROID_REQUIRE_RELEASE:-0}" == 1 &&
      "$badging" == *"application-debuggable"* ]]; then
  echo "ERROR: release APK is debuggable" >&2; exit 1
fi
[[ "$badging" == *"package: name='dev.kartpad.android'"* ]] || { echo "audit-android-package.sh: check failed (line 31)" >&2; exit 1; }
[[ "$badging" == *"versionName='$expected_version_name'"* ]] || {
  echo "ERROR: APK version name is not $expected_version_name" >&2
  exit 1
}
[[ "$badging" == *"compileSdkVersion='36'"* ]] || { echo "audit-android-package.sh: check failed (line 36)" >&2; exit 1; }
expected_min_sdk="${KARTPAD_ANDROID_EXPECTED_MIN_SDK:-28}"
case "$expected_min_sdk" in
  28|29) ;;
  *) echo "ERROR: expected Android minimum must be 28 or 29" >&2; exit 64 ;;
esac
[[ "$badging" == *"minSdkVersion:'$expected_min_sdk'"* ]] || {
  echo "ERROR: APK minimum SDK does not match $expected_min_sdk" >&2; exit 1;
}
[[ "$badging" == *"targetSdkVersion:'36'"* ]] || { echo "audit-android-package.sh: check failed (line 45)" >&2; exit 1; }
[[ "$badging" == *"native-code: 'arm64-v8a'"* ]] || { echo "audit-android-package.sh: check failed (line 46)" >&2; exit 1; }
permissions="$("$aapt2" dump permissions "$apk")"
permission_names="$(printf '%s\n' "$permissions" |
  sed -n "s/^uses-permission: name='\([^']*\)'.*$/\1/p" | sort)"
expected_permission_names="$(printf '%s\n' \
  android.permission.ACCESS_NETWORK_STATE \
  android.permission.FOREGROUND_SERVICE \
  android.permission.FOREGROUND_SERVICE_DATA_SYNC \
  android.permission.INTERNET \
  android.permission.POST_NOTIFICATIONS \
  android.permission.RECEIVE_BOOT_COMPLETED \
  android.permission.REQUEST_INSTALL_PACKAGES \
  android.permission.VIBRATE \
  android.permission.WAKE_LOCK \
  dev.kartpad.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION | sort)"
if [[ "$permission_names" != "$expected_permission_names" ]]; then
  echo "ERROR: KartPad Android permission set differs from the install-worker allowlist" >&2
  exit 1
fi
declared_permissions="$(printf '%s\n' "$permissions" |
  sed -n "s/^permission: \([^[:space:]]*\).*$/\1/p" | sort)"
if [[ "$declared_permissions" != \
      "dev.kartpad.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" ]]; then
  echo "ERROR: KartPad Android declared-permission set differs from the allowlist" >&2
  exit 1
fi

members="$(unzip -Z1 "$apk")"
if printf '%s\n' "$members" | grep -Eq '^lib/(armeabi|armeabi-v7a|x86|x86_64)/'; then
  echo "ERROR: APK contains an unintended native ABI" >&2
  exit 1
fi
if printf '%s\n' "$members" | grep -Eiq '\.(iso|gcm|gcz|ciso|wbfs|wia|rvz|sav|gci|dtm|pcap|pcapng|mobileprovision|p12|key|pem|log)$'; then
  echo "ERROR: APK contains a forbidden private-data or signing extension" >&2
  exit 1
fi
for required in \
  lib/arm64-v8a/libSDL3.so \
  lib/arm64-v8a/libc++_shared.so \
  lib/arm64-v8a/libmain.so; do
  printf '%s\n' "$members" | grep -Fxq "$required" || {
    echo "ERROR: APK is missing $required" >&2
    exit 1
  }
done
native_members="$(printf '%s\n' "$members" | grep '^lib/arm64-v8a/.*\.so$' | sort)"
expected_native_members="$(printf '%s\n' \
  lib/arm64-v8a/libSDL3.so \
  lib/arm64-v8a/libc++_shared.so \
  lib/arm64-v8a/libmain.so | sort)"
# The second game runtime (the WiiCompiled graphics layer) gets every libmain.so check.
runtime_libraries=(libmain.so)
if printf '%s\n' "$members" | grep -Fxq lib/arm64-v8a/libmain_wiicompiled.so; then
  runtime_libraries+=(libmain_wiicompiled.so)
  expected_native_members="$(printf '%s\n' "$expected_native_members" lib/arm64-v8a/libmain_wiicompiled.so | sort)"
elif [[ "${KARTPAD_ANDROID_REQUIRE_DUAL_ENGINE:-0}" == 1 ]]; then
  echo "ERROR: APK is missing lib/arm64-v8a/libmain_wiicompiled.so (dual-engine release required)" >&2
  exit 1
fi
has_discio=0
# libadrenotools' hook libraries, for a GPU driver the player installs, ship as one set.
gpu_hooks=(libhook_impl.so libmain_hook.so libfile_redirect_hook.so libgsl_alloc_hook.so)
has_gpu_hooks=0
if printf '%s\n' "$members" | grep -Eq '^lib/arm64-v8a/lib(hook_impl|main_hook|file_redirect_hook|gsl_alloc_hook)\.so$'; then
  has_gpu_hooks=1
  for hook in "${gpu_hooks[@]}"; do
    expected_native_members="$(printf '%s\n' "$expected_native_members" "lib/arm64-v8a/$hook" | sort)"
  done
fi
if printf '%s\n' "$members" | grep -Fxq lib/arm64-v8a/libkartpad_discio.so; then
  has_discio=1
  # A stale prebuilt disc reader shipped in 0.5.1 without RVZ support (#314).
  # grep -c reads the whole stream; grep -q would stop early and trip pipefail via SIGPIPE.
  rvz_marker_count="$(unzip -p "$apk" lib/arm64-v8a/libkartpad_discio.so | grep -a -F -c 'ISO, WBFS or RVZ image' || true)"
  [[ "${rvz_marker_count:-0}" -ge 1 ]] || {
    echo "ERROR: libkartpad_discio.so predates RVZ import; rebuild it with scripts/build-android-discio-probe.sh" >&2
    exit 1
  }
  expected_native_members="$(printf '%s\n' "$expected_native_members" \
    lib/arm64-v8a/libkartpad_discio.so | sort)"
fi
# The ready-to-play app (KARTPAD_ANDROID_ALLOW_GAME_PACK=1) also carries the game pack:
# KartPad's translated game code. Every other check still applies to it.
if [[ "${KARTPAD_ANDROID_ALLOW_GAME_PACK:-0}" == 1 ]]; then
  expected_native_members="$(printf '%s\n' "$expected_native_members" lib/arm64-v8a/libkartpad_game.so | sort)"
fi
[[ "$native_members" == "$expected_native_members" ]] || {
  echo "ERROR: APK native-library set differs from the A0 allowlist" >&2
  exit 1
}
asset_members="$(printf '%s\n' "$members" | grep '^assets/.' | sort || true)"
if [[ -n "$asset_members" ]]; then
  expected_asset_members="$(printf '%s\n' \
    assets/ThirdPartyLicenses/Mbed-TLS.txt \
    assets/ThirdPartyLicenses/Minizip-NG.txt | sort)"
  if printf '%s\n' "$asset_members" | grep -Fxq assets/dsp/dsp_coef.bin; then
    expected_asset_members="$(printf '%s\n' \
    assets/ThirdPartyLicenses/Mbed-TLS.txt \
    assets/ThirdPartyLicenses/Minizip-NG.txt \
    assets/dsp/dsp_coef.bin \
    assets/pipeline/initial_pipeline_cache.db \
    assets/pipeline/initial_pipeline_cache_wiicompiled.db \
    assets/wii/README.md \
    assets/wii/shared2/wc24/mbox/Readme.txt \
    assets/wii/shared2/wc24/mbox/wc24recv.ctl \
    assets/wii/shared2/wc24/mbox/wc24recv.mbx \
    assets/wii/shared2/wc24/mbox/wc24send.ctl \
    assets/wii/shared2/wc24/mbox/wc24send.mbx \
    assets/wii/shared2/wc24/misc.bin \
    assets/wii/shared2/wc24/nwc24dl.bin \
    assets/wii/shared2/wc24/nwc24fl.bin \
    assets/wii/shared2/wc24/nwc24fls.bin \
    assets/wii/shared2/wc24/nwc24msg.cbk \
    assets/wii/shared2/wc24/nwc24msg.cfg | sort)"
  fi
  if printf '%s\n' "$asset_members" | grep -Fxq assets/kartpad-build.json; then
    expected_asset_members="$(printf '%s\n' "$expected_asset_members" assets/kartpad-build.json | sort)"
  fi
  if printf '%s\n' "$asset_members" | grep -Eq '^assets/dexopt/baseline\.profm?$'; then
    # bundletool materializes AGP's two audited BUNDLE-METADATA baseline-profile
    # entries under assets/dexopt in store-derived APKs. Require the complete,
    # exact pair if either member is present.
    expected_asset_members="$(printf '%s\n' "$expected_asset_members" \
      assets/dexopt/baseline.prof \
      assets/dexopt/baseline.profm | sort)"
  fi
  [[ "$asset_members" == "$expected_asset_members" ]] || {
    echo "ERROR: APK asset set differs from the public runtime-resource allowlist" >&2
    exit 1
  }
fi

"$zipalign" -c -P 16 -v 4 "$apk" >/dev/null
audit_root="$(mktemp -d "${TMPDIR:-/tmp}/kartpad-android-audit.XXXXXX")"
trap 'rm -rf "$audit_root"' EXIT
audit_libraries=(libSDL3.so libc++_shared.so libmain.so)
if [[ "$has_discio" == 1 ]]; then
  audit_libraries+=(libkartpad_discio.so)
fi
[[ "${KARTPAD_ANDROID_ALLOW_GAME_PACK:-0}" != 1 ]] || audit_libraries+=(libkartpad_game.so)
audit_libraries+=("${runtime_libraries[@]:1}")
[[ "$has_gpu_hooks" != 1 ]] || audit_libraries+=("${gpu_hooks[@]}")
for library in "${audit_libraries[@]}"; do
  unzip -p "$apk" "lib/arm64-v8a/$library" > "$audit_root/$library"
  if "$readelf" -l "$audit_root/$library" |
      awk '$1 == "LOAD" && $NF != "0x4000" { bad = 1 } END { exit bad ? 0 : 1 }'; then
    echo "ERROR: $library contains a LOAD segment aligned below 16 KiB" >&2
    exit 1
  fi
done
for runtime in "${runtime_libraries[@]}"; do
  dynamic="$("$readelf" -d -l "$audit_root/$runtime")"
  needed="$(printf '%s\n' "$dynamic" |
    sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p' | sort)"
  expected_needed="$(printf '%s\n' \
    libc++_shared.so libc.so libdl.so libm.so libSDL3.so \
    libandroid.so liblog.so libz.so | sort)"
  [[ "$needed" == "$expected_needed" ]] || {
    echo "ERROR: $runtime dependency set differs from the allowlist" >&2
    exit 1
  }
  # Android 9's libandroid.so exports its own __emutls_get_address; the runtime
  # must reach libc++_shared.so's copy first, as the game pack does.
  first_needed="$(printf '%s\n' "$dynamic" |
    sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p' | head -1)"
  [[ "$first_needed" == libc++_shared.so ]] || {
    echo "ERROR: $runtime must list libc++_shared.so first (found $first_needed)" >&2
    exit 1
  }
  # The game pack links to libmain.so by name, so both runtimes keep that name.
  [[ "$dynamic" == *"Library soname: [libmain.so]"* ]] || {
    echo "ERROR: $runtime is not named libmain.so" >&2
    exit 1
  }
  [[ "$dynamic" == *"GNU_RELRO"* ]] || { echo "audit-android-package.sh: check failed (line 183)" >&2; exit 1; }
  if ! printf '%s\n' "$dynamic" | grep -Eq 'GNU_STACK .* RW  0x0$'; then
    echo "ERROR: $runtime does not have a non-executable stack" >&2
    exit 1
  fi
done
# A runtime built with the GPU driver loader needs its hooks; the hooks carry their own C++
# runtime so they load in adrenotools' linker namespace.
for runtime in "${runtime_libraries[@]}"; do
  if grep -a -F -q adrenotools-libvulkan "$audit_root/$runtime" && [[ "$has_gpu_hooks" != 1 ]]; then
    echo "ERROR: $runtime loads GPU drivers but the APK has no hook libraries" >&2
    exit 1
  fi
done
if [[ "$has_gpu_hooks" == 1 ]]; then
  for hook in "${gpu_hooks[@]}"; do
    hook_dynamic="$("$readelf" -d -l "$audit_root/$hook")"
    hook_needed="$(printf '%s\n' "$hook_dynamic" |
      sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p' | sort)"
    expected_hook_needed="$(printf '%s\n' libandroid.so libc.so libdl.so liblog.so libm.so | sort)"
    [[ "$hook" == libhook_impl.so ]] ||
      expected_hook_needed="$(printf '%s\n' "$expected_hook_needed" libhook_impl.so | sort)"
    [[ "$hook_needed" == "$expected_hook_needed" ]] || {
      echo "ERROR: $hook dependency set differs from the allowlist" >&2
      exit 1
    }
    if ! printf '%s\n' "$hook_dynamic" | grep -Eq 'GNU_STACK .* RW  0x0$'; then
      echo "ERROR: $hook does not have a non-executable stack" >&2
      exit 1
    fi
  done
fi
if [[ "$has_discio" == 1 ]]; then
  discio_dynamic="$("$readelf" -d -l "$audit_root/libkartpad_discio.so")"
  discio_needed="$(printf '%s\n' "$discio_dynamic" |
    sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p' | sort)"
  expected_discio_needed="$(printf '%s\n' \
    libc++_shared.so libc.so libdl.so libm.so libEGL.so \
    libandroid.so liblog.so | sort)"
  [[ "$discio_needed" == "$expected_discio_needed" ]] || {
    echo "ERROR: libkartpad_discio.so dependency set differs from the allowlist" >&2
    exit 1
  }
  [[ "$discio_dynamic" == *"GNU_RELRO"* ]] || { echo "audit-android-package.sh: check failed (line 199)" >&2; exit 1; }
  if ! printf '%s\n' "$discio_dynamic" | grep -Eq 'GNU_STACK .* RW  0x0$'; then
    echo "ERROR: libkartpad_discio.so does not have a non-executable stack" >&2
    exit 1
  fi
fi
for runtime in "${runtime_libraries[@]}"; do
  main_symbols="$("$readelf" --wide --dyn-syms "$audit_root/$runtime")"
  [[ "$main_symbols" == *" SDL_main"* ]] || {
    echo "ERROR: $runtime does not export SDL_main" >&2
    exit 1
  }
  for symbol in \
    Java_dev_kartpad_android_KartPadSurface_nativeBeginSurfaceMutation \
    Java_dev_kartpad_android_KartPadSurface_nativeEndSurfaceMutation \
    Java_dev_kartpad_android_RetroRewindArchiveExtractor_nativeExtract; do
    [[ "$main_symbols" == *" $symbol"* ]] || {
      echo "ERROR: $runtime does not export $symbol" >&2
      exit 1
    }
  done
done
sdl_symbols="$("$readelf" --wide --dyn-syms "$audit_root/libSDL3.so")"
if [[ "$has_discio" == 1 ]]; then
  discio_symbols="$("$readelf" --wide --dyn-syms "$audit_root/libkartpad_discio.so")"
  [[ "$discio_symbols" == *" Java_dev_kartpad_android_KartPadDiscImageImporter_nativeExtract"* ]] || {
    echo "ERROR: libkartpad_discio.so does not export the disc-image importer" >&2
    exit 1
  }
fi
[[ "$sdl_symbols" == *" JNI_OnLoad@@"* ]] || {
  echo "ERROR: libSDL3.so does not export its JNI registration entry" >&2
  exit 1
}
unzip -p "$apk" | strings > "$audit_root/apk.strings"
if grep -Eq '/Users/|Mario Kart Wii\.(iso|wbfs)' "$audit_root/apk.strings"; then
  echo "ERROR: APK contains a private path or game-data name" >&2
  exit 1
fi
key_markers="$(grep -E -- '-----(BEGIN|END) (RSA |EC |OPENSSH )?PRIVATE KEY-----' \
  "$audit_root/apk.strings" | sort || true)"
expected_key_markers=""
# Every Android runtime links KartPad's pinned Mbed TLS 4 parser archives.
key_marker_repetitions=$((2 * ${#runtime_libraries[@]}))
# The coreless disc-import library (libkartpad_discio.so) links no TLS code,
# so it adds no parser strings.
if (( key_marker_repetitions > 0 )); then
  # mbedTLS's PEM parser contains these six format delimiters as code strings;
  # exact cardinality prevents an actual packaged PEM block from hiding there.
  private_key_suffix='PRIVATE KEY-----'
  expected_key_markers="$(
    for ((index = 0; index < key_marker_repetitions; ++index)); do
      printf '%s\n' \
        "-----BEGIN EC $private_key_suffix" \
        "-----BEGIN $private_key_suffix" \
        "-----BEGIN RSA $private_key_suffix" \
        "-----END EC $private_key_suffix" \
        "-----END $private_key_suffix" \
        "-----END RSA $private_key_suffix"
    done | sort
  )"
fi
if [[ "$key_markers" != "$expected_key_markers" ]]; then
  echo "ERROR: APK contains an unexpected private-key marker" >&2
  exit 1
fi

echo "Android APK audit passed."
echo "apk_sha256=$(shasum -a 256 "$apk" | awk '{print $1}')"
