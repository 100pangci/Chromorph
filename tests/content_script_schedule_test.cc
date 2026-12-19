// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "engine/extension_apk/content_script_schedule.h"
#include "engine/extension_apk/network_renderer.h"
#include "engine/extension_apk/script_frame_tree.h"

#include <cassert>
#include <map>
#include <string>

int main() {
  chromorph::ContentScriptSchedule freeze;
  assert(freeze.complete());
  assert(freeze.Append(0) && freeze.Append(2));
  assert(!freeze.complete());
  assert(freeze.Claim(0) && !freeze.complete());
  assert(!freeze.Claim(1) && !freeze.complete());
  assert(freeze.Claim(2) && freeze.complete());
  using Tree = chromorph::ScriptFrameTree;
  Tree frames(1, "main");
  assert(!frames.Add(1, 2, 2, "a", "u", "o"));
  assert(!frames.Add(1, 0, 2, "main", "u", "o"));
  assert(frames.Add(1, 0, 2, "a", "u", "o"));
  assert(!frames.Add(1, 0, 2, "b", "u", "o"));
  assert(!frames.Add(2, 1, 2, "a", "u", "o"));
  assert(frames.Add(2, 1, 2, "b", "u", "o"));
  assert(frames.nodes().at(2).parent_document == "a");
  Tree next_tree(1, "main");
  assert(next_tree.Add(1, 0, 2, "c", "u", "o"));
  assert(next_tree.Add(2, 1, 2, "b", "u", "o"));
  assert(!next_tree.Retains(1, frames.nodes().at(1)));
  assert(!next_tree.Retains(2, frames.nodes().at(2)));
  assert(Tree::Matches(2, "b", 2, ""));
  assert(Tree::Matches(2, "b", -1, "b"));
  assert(Tree::Matches(2, "b", 2, "b"));
  assert(!Tree::Matches(2, "b", 1, "b"));
  assert(!Tree::Matches(2, "b", 2, "a"));
  assert(!Tree::Matches(2, "b", 0, ""));
  assert(!Tree::Matches(2, "b", -2, ""));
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
