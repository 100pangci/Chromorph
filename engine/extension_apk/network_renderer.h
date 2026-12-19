// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef ENGINE_EXTENSION_APK_NETWORK_RENDERER_H_
#define ENGINE_EXTENSION_APK_NETWORK_RENDERER_H_

namespace chromorph {

// Called on the runtime UI thread after pruning expired documents. The
// caller allocates through Chromium's own child-ID generator. A Chrome
// renderer number is meaningful only within its authenticated session.
template <class Documents, class Context, class Peer, class Allocate>
auto NetworkRenderer(const Documents& live, Context* owner, const Peer& peer,
                     int process, Allocate allocate) {
  for (const auto& entry : live) {
    const auto& active = entry.second;
    if (active.owner == owner && active.peer == peer &&
        active.process == process) {
      return active.child;
    }
  }
  return allocate();
}

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_NETWORK_RENDERER_H_
