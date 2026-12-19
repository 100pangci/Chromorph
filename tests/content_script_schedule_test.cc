// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "engine/extension_apk/content_script_schedule.h"
#include "engine/extension_apk/network_renderer.h"

#include <cassert>
#include <map>
#include <string>

int main() {
  struct Document {
    int* owner;
    std::string peer;
    int process;
    int child;
  };
  int profile = 0, other = 0, next = 42;
  std::map<int, Document> live;
  const auto reserve = [&](int* owner, const std::string& peer, int process) {
    return chromorph::NetworkRenderer(live, owner, peer, process,
                                     [&] { return ++next; });
  };
  const int child = reserve(&profile, "one", 1);
  assert(child == 43);
  live.emplace(7, Document{&profile, "one", 1, child});
  assert(reserve(&profile, "one", 1) == child);
  assert(reserve(&profile, "two", 1) != child);
  assert(reserve(&other, "one", 1) != child);
  assert(reserve(&profile, "one", 2) != child);
  live.clear();
  assert(reserve(&profile, "one", 1) != child);

  chromorph::ContentScriptSchedule schedule;
  assert(!schedule.Claim(0));
  assert(!schedule.Append(-1));
  assert(!schedule.Append(3));
  assert(schedule.Append(0));
  assert(schedule.Append(0));
  assert(schedule.Append(2));
  assert(!schedule.Append(1));
  assert(!schedule.Claim(1));
  assert(!schedule.Claim(2));
  assert(!schedule.started());
  assert(schedule.Claim(0));
  assert(schedule.started());
  assert(!schedule.Append(2));
  assert(!schedule.Claim(0));
  assert(schedule.Claim(2));
  assert(!schedule.Claim(2));
  chromorph::ContentScriptSchedule deferred;
  for (int i = 0; i < 32; ++i) {
    assert(deferred.Append(1));
  }
  assert(!deferred.Append(1));
  assert(!deferred.Claim(0));
  assert(deferred.Claim(1));
  assert(!deferred.Claim(1));
}
