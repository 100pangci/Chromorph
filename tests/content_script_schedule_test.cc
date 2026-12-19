// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "engine/extension_apk/content_script_schedule.h"

#include <cassert>

int main() {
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
