#pragma once

namespace kartpad::android {

struct DisplaySettings {
  bool show_fps = true;
  int fps_size = 0;
  int aspect_mode = 2;
  float resolution_scale = 1.0f;
};

// Android's UI thread publishes settings; the runtime/render thread consumes
// the newest complete snapshot at its normal per-frame settings boundary.
void PublishDisplaySettings(const DisplaySettings& settings) noexcept;
bool ConsumeDisplaySettings(DisplaySettings* settings) noexcept;
// Non-consuming read of the newest published snapshot (for cold-launch SCGetAspectRatio / startup).
bool PeekDisplaySettings(DisplaySettings* settings) noexcept;

// Published whenever the Android host applies 120 FPS Races so the game thread
// always re-applies it after Aurora/runtime startup even if the UI call raced
// ahead of aurora_initialize().
void PublishFrameInterpolationFps(int fps) noexcept;
bool ConsumeFrameInterpolationFps(int* fps) noexcept;

}  // namespace kartpad::android
