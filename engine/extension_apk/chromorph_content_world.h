// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_WORLD_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_WORLD_H_

#include <memory>
#include <string>

#include "base/values.h"
#include "extensions/browser/api/messaging/message_port.h"

namespace content {
class BrowserContext;
}

namespace chromorph {
void InstallHostScriptExecutor();
void RevokeSavedWorlds(const std::string& extension_id);
base::DictValue ExchangeContent(content::BrowserContext* context,
                                const base::DictValue& request);
std::unique_ptr<extensions::MessagePort> HostContentReceiver(
    content::BrowserContext* context,
    const std::string& extension_id,
    const extensions::PortId& port,
    int tab,
    int frame,
    const std::string& document,
    extensions::mojom::ChannelType type);
void CloseContentWorlds(content::BrowserContext* context);
}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_WORLD_H_
