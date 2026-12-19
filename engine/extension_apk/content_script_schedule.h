// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef ENGINE_EXTENSION_APK_CONTENT_SCRIPT_SCHEDULE_H_
#define ENGINE_EXTENSION_APK_CONTENT_SCRIPT_SCHEDULE_H_

#include <array>
#include <cstddef>
#include <span>

namespace chromorph {

// Wire order, independent of mojom enum values. Only the runtime constructs
// the file list. A claim consumes a whole group before returning to Binder.
class ContentScriptSchedule {
 public:
  enum Stage { kStart = 0, kEnd = 1, kIdle = 2 };
  bool Append(int stage) {
    if (next_ || count_ == stages_.size() || stage < kStart || stage > kIdle ||
        (count_ && stage < stages_[count_ - 1])) {
      return false;
    }
    stages_[count_++] = stage;
    return true;
  }

  bool Claim(int stage) {
    if (next_ == count_ || stages_[next_] != stage) {
      return false;
    }
    while (next_ < count_ && stages_[next_] == stage) {
      ++next_;
    }
    return true;
  }

  bool started() const { return next_ != 0; }
  bool complete() const { return next_ == count_; }
  std::span<const int> stages() const { return std::span(stages_).first(count_); }

 private:
  std::array<int, 32> stages_{};
  std::size_t count_ = 0;
  std::size_t next_ = 0;
};

}  // namespace chromorph
#endif  // ENGINE_EXTENSION_APK_CONTENT_SCRIPT_SCHEDULE_H_
