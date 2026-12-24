#include <jni.h>

#include <array>
#include <cstdint>
#include <limits>
#include <string>
#include <vector>

#include <aurora/input.hpp>

namespace {

constexpr uint32_t kMaxVisibleControllers = 32;

std::string SanitizeName(const char* raw) {
  std::string result = (raw != nullptr && raw[0] != '\0') ? raw : "Controller";
  for (char& value : result) {
    if (value == '\t' || value == '\n' || value == '\r') {
      value = ' ';
    }
  }
  return result;
}

jstring ToJavaString(JNIEnv* env, const std::string& text) {
  std::vector<char16_t> utf16;
  utf16.reserve(text.size());
  for (std::size_t i = 0; i < text.size();) {
    const uint8_t byte = static_cast<uint8_t>(text[i]);
    uint32_t codePoint = 0xfffdu;
    std::size_t step = 1;
    if (byte < 0x80u) {
      codePoint = byte;
    } else if ((byte & 0xe0u) == 0xc0u && i + 1 < text.size() &&
               (static_cast<uint8_t>(text[i + 1]) & 0xc0u) == 0x80u) {
      const uint32_t decoded =
          ((byte & 0x1fu) << 6) | (static_cast<uint8_t>(text[i + 1]) & 0x3fu);
      if (decoded >= 0x80u) {
        codePoint = decoded;
        step = 2;
      }
    } else if ((byte & 0xf0u) == 0xe0u && i + 2 < text.size() &&
               (static_cast<uint8_t>(text[i + 1]) & 0xc0u) == 0x80u &&
               (static_cast<uint8_t>(text[i + 2]) & 0xc0u) == 0x80u) {
      const uint32_t decoded = ((byte & 0x0fu) << 12) |
          ((static_cast<uint8_t>(text[i + 1]) & 0x3fu) << 6) |
          (static_cast<uint8_t>(text[i + 2]) & 0x3fu);
      if (decoded >= 0x800u && (decoded < 0xd800u || decoded > 0xdfffu)) {
        codePoint = decoded;
        step = 3;
      }
    } else if ((byte & 0xf8u) == 0xf0u && i + 3 < text.size() &&
               (static_cast<uint8_t>(text[i + 1]) & 0xc0u) == 0x80u &&
               (static_cast<uint8_t>(text[i + 2]) & 0xc0u) == 0x80u &&
               (static_cast<uint8_t>(text[i + 3]) & 0xc0u) == 0x80u) {
      const uint32_t decoded = ((byte & 0x07u) << 18) |
          ((static_cast<uint8_t>(text[i + 1]) & 0x3fu) << 12) |
          ((static_cast<uint8_t>(text[i + 2]) & 0x3fu) << 6) |
          (static_cast<uint8_t>(text[i + 3]) & 0x3fu);
      if (decoded >= 0x10000u && decoded <= 0x10ffffu) {
        codePoint = decoded;
        step = 4;
      }
    }
    i += step;
    if (codePoint <= 0xffffu) {
      utf16.push_back(static_cast<char16_t>(codePoint));
    } else {
      codePoint -= 0x10000u;
      utf16.push_back(static_cast<char16_t>(0xd800u + (codePoint >> 10)));
      utf16.push_back(static_cast<char16_t>(0xdc00u + (codePoint & 0x3ffu)));
    }
  }
  return env->NewString(reinterpret_cast<const jchar*>(utf16.data()),
                        static_cast<jsize>(utf16.size()));
}

}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeControllerDevices(
    JNIEnv* env, jobject) {
  std::array<uint32_t, kMaxVisibleControllers> instances{};
  std::array<int32_t, kMaxVisibleControllers> players{};
  const uint32_t count = aurora::input::list_standard_gamepads(
      instances.data(), players.data(), kMaxVisibleControllers);
  jclass stringClass = env->FindClass("java/lang/String");
  if (stringClass == nullptr) {
    return nullptr;
  }
  jobjectArray output = env->NewObjectArray(count, stringClass, nullptr);
  env->DeleteLocalRef(stringClass);
  if (output == nullptr) {
    return nullptr;
  }
  for (uint32_t index = 0; index < count; ++index) {
    std::array<char, 257> name{};
    const bool gotName = aurora::input::copy_standard_gamepad_name(
        instances[index], name.data(), name.size());
    const std::string row = std::to_string(instances[index]) + "\t" +
        std::to_string(players[index]) + "\t" +
        SanitizeName(gotName ? name.data() : nullptr);
    jstring value = ToJavaString(env, row);
    if (value == nullptr || env->ExceptionCheck()) {
      return nullptr;
    }
    env->SetObjectArrayElement(output, index, value);
    env->DeleteLocalRef(value);
  }
  return output;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeAssignControllerPlayer(
    JNIEnv*, jobject, jlong instance, jint player) {
  if (instance < 0 ||
      static_cast<uint64_t>(instance) > std::numeric_limits<uint32_t>::max() ||
      player < 0) {
    return JNI_FALSE;
  }
  return aurora::input::assign_standard_gamepad(
      static_cast<uint32_t>(instance), static_cast<uint32_t>(player))
      ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeClearControllerPlayer(
    JNIEnv*, jobject, jint player) {
  if (player < 0) {
    return JNI_FALSE;
  }
  return aurora::input::clear_standard_gamepad_player(
      static_cast<uint32_t>(player)) ? JNI_TRUE : JNI_FALSE;
}
