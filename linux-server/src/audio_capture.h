#pragma once

#include <cstddef>
#include <cstdint>
#include <functional>

// Captures the default PulseAudio sink's monitor source (or the source named
// by REMOTE_DESKTOP_AUDIO_SOURCE) and emits raw PCM to the sink. Fixed format,
// matching the Android AudioPlayer and Linux viewer:
//   48000 Hz, stereo, S16LE, 5 ms frames (240 samples/channel, 960 bytes).
// The sink is invoked from the capture thread; it must be fast and
// thread-safe (the UDP broadcast path is).
void start_audio_capture(std::function<void(const uint8_t*, size_t)> sink);
void stop_audio_capture();