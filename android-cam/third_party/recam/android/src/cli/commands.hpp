#pragma once

namespace recam::cli {

int inject();
int stop();
int status();
int watch();
// argv[0] is "feed"; supports --no-test-pattern, --filter <all|front|back>, --idle-timeout-ms <ms>, or [FILE].
int feed(int argc, char** argv);
// argv[0] is "filter"; argv[1] is "all", "front", or "back".
int filter(int argc, char** argv);
// argv[0] is "enable"; argv[1] is "1"/"on"/"true" or "0"/"off"/"false".
int enable(int argc, char** argv);
// argv[0] is "transform"; argv[1] is rotation override (-1=auto, 0/90/180/270), argv[2] is mirror (0/1).
int transform(int argc, char** argv);
// argv[0] is "haptic"; argv[1] is "1"/"on"/"true" or "0"/"off"/"false".
int haptic(int argc, char** argv);
// Clears published frames from all lanes so the physical camera resumes immediately.
int clear();

}  // namespace recam::cli
