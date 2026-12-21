// Per-stream camera lens facing detection & runtime filtering inside cameraserver.
#pragma once

#include <stdint.h>
#include "../common/shmframe.hpp"

namespace recam {

// Callback trampolines entered via framehook's CallbackScope so retirement drains cleanly.
int32_t lens_filter_on_configure_streams(void* device, int32_t opMode, const void* sessionParams,
                                         int64_t notify, bool active);
int32_t lens_filter_on_finish_configuration(void* stream, void* outAllocated, bool active);
int32_t lens_filter_on_configure_queue(void* stream, bool active);
int32_t lens_filter_on_disconnect_stream(void* stream, int64_t force, bool active);
int32_t lens_filter_on_get_endpoint_usage(void* stream, uint64_t* usageOut, bool active);
int32_t lens_filter_on_hal_configure_streams(void* thiz, const void* sessionParams,
                                             void* streamList, const void* surfaceIds,
                                             int64_t logId, bool active);

bool     lens_filter_install(uintptr_t onConfigureStreams,
                             uintptr_t onFinishConfiguration,
                             uintptr_t onConfigureQueue,
                             uintptr_t onDisconnectStream,
                             uintptr_t onGetEndpointUsage,
                             uintptr_t onHalConfigureStreams);
bool     lens_filter_remove();
uint32_t lens_filter_hook_count();

// Evaluates whether `stream` should be substituted under `filterMode` (kLensFilterAll/Front/Back).
// Writes the detected facing (kLensFacing*) and sensor orientation (0/90/180/270) if non-null.
bool lens_filter_allows(const void* stream, uint32_t filterMode, uint32_t* outFacing,
                        int32_t* outSensorOrientation = nullptr);

// Records frame activity on `stream` (from returnBufferCheckedLocked) and refreshes ShmHeader camera state.
void lens_filter_on_frame_activity(const void* stream, uint32_t width, uint32_t height);

}  // namespace recam
