#include "kartpad/android/runtime_settings.hpp"

#include <mutex>

namespace kartpad::android {
namespace {

std::mutex g_mutex;
DisplaySettings g_settings;
bool g_published = false;
bool g_pending = false;
int g_frameInterpolationFps = 0;
bool g_frameInterpolationPending = false;

}  // namespace

void PublishDisplaySettings(const DisplaySettings& settings) noexcept {
  const std::lock_guard lock(g_mutex);
  g_settings = settings;
  g_published = true;
  g_pending = true;
}

bool ConsumeDisplaySettings(DisplaySettings* settings) noexcept {
  if (settings == nullptr) return false;
  const std::lock_guard lock(g_mutex);
  if (!g_pending) return false;
  *settings = g_settings;
  g_pending = false;
  return true;
}

// Forward-declared in android runtime sc.cpp/main.cpp rather than runtime_settings.hpp
// so adding a non-consuming startup read preserves the existing pack interface fingerprint.
bool PeekDisplaySettings(DisplaySettings* settings) noexcept {
  if (settings == nullptr) return false;
  const std::lock_guard lock(g_mutex);
  if (!g_published) return false;
  *settings = g_settings;
  return true;
}

void PublishFrameInterpolationFps(int fps) noexcept {
  const std::lock_guard lock(g_mutex);
  g_frameInterpolationFps = fps == 120 ? 120 : 0;
  g_frameInterpolationPending = true;
}

bool ConsumeFrameInterpolationFps(int* fps) noexcept {
  if (fps == nullptr) return false;
  const std::lock_guard lock(g_mutex);
  if (!g_frameInterpolationPending) return false;
  *fps = g_frameInterpolationFps;
  g_frameInterpolationPending = false;
  return true;
}

}  // namespace kartpad::android
