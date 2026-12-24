#include <jni.h>
#include <SDL3/SDL_hints.h>
#include <SDL3/SDL_system.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>

#include "kartpad/android/controller_mapping.hpp"
#include "kartpad/android/runtime_settings.hpp"
#include "kartpad/graphics/bloom_setting.hpp"
#include "runtime_config.h"

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeReloadRuntimeConfig(
    JNIEnv* env, jobject) {
  try {
    RuntimeConfigFile::Reload();
  } catch (const std::exception& error) {
    const auto exception = env->FindClass("java/lang/IllegalStateException");
    if (exception) env->ThrowNew(exception, error.what());
  }
}

// The runtime's live audio backend and sound-category levels (in this library).
// Declared here rather than including the runtime headers, which aren't on this target's path.
class AudioBackend {
 public:
  static AudioBackend& Instance();
  void SetMuted(bool muted);
};
namespace MusicAttenuation {
void SetMusicVolume(float volume) noexcept;
void SetSoundEffectsVolume(float volume) noexcept;
void SetUiVolume(float volume) noexcept;
void SetVoicesVolume(float volume) noexcept;
}  // namespace MusicAttenuation

// "30 FPS races" (runtime/src/hle/frame_rate_lock.cpp, in this library).
extern "C" void RuntimeSetThirtyFpsRaces(bool enabled) noexcept;
// "Simpler computer karts" (runtime/src/hle/low_detail_karts.cpp, in this library).
extern "C" void RuntimeSetLowDetailComputerKarts(bool enabled) noexcept;
// Race frame rate, -1 outside races where 30 FPS Races applies (frame_rate_lock.cpp, in this library).
extern "C" float RuntimeRaceFramesPerSecond() noexcept;
// Frame interpolation & Vulkan pipeline/copy-filter options in Aurora (exported by both engines).
extern "C" void aurora_set_frame_interpolation_fps(uint32_t targetFps);
extern "C" void aurora_set_skip_unready_pipelines(bool enabled);
extern "C" void aurora_set_disable_copy_filter(bool disabled);
// Shader pipeline prewarm inspection & scene replay (exported by both aurora-main and aurora-wiicompiled).
struct AuroraStatsHeader {
  uint32_t queuedPipelines;
  uint32_t createdPipelines;
  uint32_t drawCallCount;
};
extern "C" const AuroraStatsHeader* aurora_get_stats();
extern "C" uint32_t aurora_get_queued_pipeline_count();
extern "C" bool aurora_get_pipeline_prewarm_progress(uint32_t* remaining, uint32_t* total);
extern "C" void aurora_set_pipeline_scene(uint64_t scene);

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeEnableActivityRecreation(
    JNIEnv*, jobject) {
  SDL_SetHint(SDL_HINT_ANDROID_ALLOW_RECREATE_ACTIVITY, "1");
}

// Music, and game sounds (effects, voices, menus), 0 to 1. Takes effect immediately; KartPad also
// saves both in Config.toml, which the runtime applies at the next start.
extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplySoundLevels(
    JNIEnv*, jobject, jfloat music, jfloat sounds) {
  const float rawMusic = static_cast<float>(music);
  const float rawSounds = static_cast<float>(sounds);
  const float musicLevel = std::isfinite(rawMusic) ? std::clamp(rawMusic, 0.0f, 1.0f) : 1.0f;
  const float soundsLevel = std::isfinite(rawSounds) ? std::clamp(rawSounds, 0.0f, 1.0f) : 1.0f;
  AudioBackend::Instance().SetMuted(false);
  MusicAttenuation::SetMusicVolume(musicLevel);
  MusicAttenuation::SetSoundEffectsVolume(soundsLevel);
  MusicAttenuation::SetVoicesVolume(soundsLevel);
  MusicAttenuation::SetUiVolume(soundsLevel);
  std::printf("[KartPadSound] music=%.2f sounds=%.2f muted=false\n", musicLevel, soundsLevel);
  std::fflush(stdout);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyDisplaySettings(
    JNIEnv*, jobject, jboolean show_fps, jint fps_size, jint aspect_mode,
    jfloat resolution_scale) {
  kartpad::android::PublishDisplaySettings({
      .show_fps = show_fps == JNI_TRUE,
      .fps_size = static_cast<int>(fps_size),
      .aspect_mode = static_cast<int>(aspect_mode),
      .resolution_scale = static_cast<float>(resolution_scale),
  });
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeIsBloomDisabled(JNIEnv*, jobject) {
  return kartpad::graphics::BloomDisabled() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeSetBloomDisabled(
    JNIEnv*, jobject, jboolean disabled) {
  return kartpad::graphics::SetBloomDisabled(disabled == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

// Takes effect when the next race picks its frame rate.
extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyThirtyFpsRaces(
    JNIEnv*, jobject, jboolean enabled) {
  RuntimeSetThirtyFpsRaces(enabled == JNI_TRUE);
  std::printf("[KartPadFrameRate] thirty_fps_races=%s\n", enabled == JNI_TRUE ? "on" : "off");
  std::fflush(stdout);
}

// Takes effect when the next race loads its karts.
extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplySimplerComputerKarts(
    JNIEnv*, jobject, jboolean enabled) {
  RuntimeSetLowDetailComputerKarts(enabled == JNI_TRUE);
  std::printf("[KartPadKarts] simpler_computer_karts=%s\n", enabled == JNI_TRUE ? "on" : "off");
  std::fflush(stdout);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeRaceFramesPerSecond(JNIEnv*, jobject) {
  return RuntimeRaceFramesPerSecond();
}

// 0 (off) or 120. Interpolated frames are drawn only in races; the game itself still runs at 60.
extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyFrameInterpolation(
    JNIEnv*, jobject, jint fps) {
  const uint32_t target = fps == 120 ? 120u : 0u;
  kartpad::android::PublishFrameInterpolationFps(static_cast<int>(target));
  aurora_set_frame_interpolation_fps(target);
  std::printf("[KartPadFrameRate] frame_interpolation_fps=%u\n", target);
  std::fflush(stdout);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplySkipUnreadyPipelines(
    JNIEnv*, jobject, jboolean enabled) {
  const bool value = enabled == JNI_TRUE;
  aurora_set_skip_unready_pipelines(value);
  std::printf("[KartPadVulkan] skip_unready_pipelines=%s\n", value ? "on" : "off");
  std::fflush(stdout);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyDisableCopyFilter(
    JNIEnv*, jobject, jboolean disabled) {
  const bool value = disabled == JNI_TRUE;
  aurora_set_disable_copy_filter(value);
  std::printf("[KartPadVulkan] disable_copy_filter=%s\n", value ? "on" : "off");
  std::fflush(stdout);
}

// Launch shader precompilation progress (#614):
// [0]=prewarmActive (0/1), [1]=prewarmRemaining, [2]=prewarmTotal, [3]=queuedPipelines, [4]=createdPipelines.
extern "C" JNIEXPORT jintArray JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeGetShaderPrecompileProgress(
    JNIEnv* env, jobject) {
  uint32_t remaining = 0;
  uint32_t total = 0;
  const bool active = aurora_get_pipeline_prewarm_progress(&remaining, &total);
  const uint32_t queued = aurora_get_queued_pipeline_count();
  const AuroraStatsHeader* stats = aurora_get_stats();
  const uint32_t created = stats != nullptr ? stats->createdPipelines : 0u;
  jint values[5] = {
      active ? 1 : 0,
      static_cast<jint>(remaining),
      static_cast<jint>(total),
      static_cast<jint>(queued),
      static_cast<jint>(created),
  };
  jintArray result = env->NewIntArray(5);
  if (result != nullptr) {
    env->SetIntArrayRegion(result, 0, 5, values);
  }
  return result;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeTriggerShaderPrecompileScene(
    JNIEnv*, jobject, jlong scene) {
  aurora_set_pipeline_scene(static_cast<uint64_t>(scene));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyControllerMapping(
    JNIEnv* env, jobject, jintArray values) {
  if (values == nullptr || env->GetArrayLength(values) != 12) return;
  jint raw[12]{};
  env->GetIntArrayRegion(values, 0, 12, raw);
  if (env->ExceptionCheck()) return;
  kartpad::android::ControllerButtonMapping mapping{};
  for (std::size_t index = 0; index < mapping.size(); ++index) {
    if (raw[index] < 0 || raw[index] >= static_cast<jint>(kartpad::android::kMappablePhysicalButtons.size())) return;
    mapping[index] = static_cast<uint8_t>(raw[index]);
  }
  kartpad::android::PublishControllerButtonMapping(mapping);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyControllerAutoAccelerate(
    JNIEnv*, jobject, jboolean enabled) {
  kartpad::android::PublishControllerAutoAccelerate(enabled == JNI_TRUE);
}

namespace {
// KartPadDeviceRumble.setActive, resolved on the UI thread: the game thread's
// class loader cannot find app classes.
std::atomic<jclass> g_deviceRumbleClass{nullptr};
std::atomic<jmethodID> g_deviceRumbleSetActive{nullptr};
std::atomic<bool> g_deviceRumbleActive{false};
}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeApplyControllerRumble(
    JNIEnv* env, jobject, jboolean enabled, jint strengthPercent) {
  if (g_deviceRumbleClass.load(std::memory_order_acquire) == nullptr) {
    if (jclass local = env->FindClass("dev/kartpad/android/KartPadDeviceRumble")) {
      const jmethodID setActive = env->GetStaticMethodID(local, "setActive", "(Z)V");
      if (setActive != nullptr) {
        g_deviceRumbleSetActive.store(setActive, std::memory_order_release);
        auto globalRef = static_cast<jclass>(env->NewGlobalRef(local));
        if (globalRef != nullptr) {
          jclass expected = nullptr;
          if (!g_deviceRumbleClass.compare_exchange_strong(
                  expected, globalRef, std::memory_order_acq_rel, std::memory_order_acquire)) {
            env->DeleteGlobalRef(globalRef);
          }
        }
      }
      env->DeleteLocalRef(local);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
  }
  kartpad::android::PublishControllerRumble(enabled == JNI_TRUE, strengthPercent);
}

void kartpad::android::SetDeviceRumble(const bool active) noexcept {
  const jclass target = g_deviceRumbleClass.load(std::memory_order_acquire);
  const jmethodID setActive = g_deviceRumbleSetActive.load(std::memory_order_acquire);
  auto* env = static_cast<JNIEnv*>(SDL_GetAndroidJNIEnv());
  if (target == nullptr || setActive == nullptr || env == nullptr) return;
  if (g_deviceRumbleActive.exchange(active, std::memory_order_acq_rel) == active) return;
  env->CallStaticVoidMethod(target, setActive, active ? JNI_TRUE : JNI_FALSE);
  if (env->ExceptionCheck()) env->ExceptionClear();
}

#include "kartpad/ghost/rkg.h"
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_kartpad_android_KartPadActivity_nativeGhostTransfer(
    JNIEnv* env, jobject, jbyteArray save, jbyteArray ghost, jint license, jint slot, jboolean downloaded) {
  try {
    if (!save || env->GetArrayLength(save) != kartpad::ghost::SaveBytes) return nullptr;
    std::vector<uint8_t> s(kartpad::ghost::SaveBytes);
    env->GetByteArrayRegion(save,0,s.size(),reinterpret_cast<jbyte*>(s.data()));
    if(env->ExceptionCheck()) return nullptr;
    std::vector<uint8_t> result;
    if(ghost){
      auto n=env->GetArrayLength(ghost);if(n<0x90||n>kartpad::ghost::GhostBytes)return nullptr;
      std::vector<uint8_t> g(n);env->GetByteArrayRegion(ghost,0,n,reinterpret_cast<jbyte*>(g.data()));
      if(env->ExceptionCheck())return nullptr;
      result=kartpad::ghost::Import(s,g,license);
    }else result=kartpad::ghost::Export(s,license,slot,downloaded);
    auto out=env->NewByteArray(result.size());if(out)env->SetByteArrayRegion(out,0,result.size(),reinterpret_cast<const jbyte*>(result.data()));return out;
  } catch (const std::exception& error) {
    // Keep validation failures distinguishable from an empty license.
    const auto exception = env->FindClass("java/lang/IllegalArgumentException");
    if (exception) env->ThrowNew(exception, error.what());
    return nullptr;
  }
}
