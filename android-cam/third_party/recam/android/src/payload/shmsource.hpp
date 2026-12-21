// FrameSource backed by a shared frame ring the payload creates and a helper fills.
#pragma once

#include <stdint.h>
#include "framesource.hpp"
#include "../common/shmframe.hpp"

namespace recam {

// Returns the memfd, which the payload publishes for a feeder to open.
bool shmsource_create(int* fdOut, uint64_t* sizeOut);

// Only after hook substitution has been disabled and in-flight callbacks drained.
void shmsource_destroy();

// nullptr if the ring was never created or has been released.
FrameSource* shmsource_get();

// Runtime hot-switchable controls stored in ShmHeader.
uint32_t shmsource_lens_filter();
bool     shmsource_allow_colorbars();
bool     shmsource_substitute_enabled();

// Ensures a lane is registered for (w, h) and returns true only if a fresh
// real frame is currently available in that lane (for zero-overhead idle passthrough).
bool shmsource_has_fresh_frame(uint32_t w, uint32_t h);

// Diagnostic counters updated by lens_filter / framehook.
void shmsource_record_lens_detected(uint32_t facing);
void shmsource_record_filtered_out();

// Publishes real-time system camera state (after lensFilter evaluation) into ShmHeader.
void shmsource_update_camera_state(uint32_t state,
                                   uint32_t activeStreams,
                                   uint32_t targetWidth,
                                   uint32_t targetHeight,
                                   uint64_t lastActivityMs);

}  // namespace recam
