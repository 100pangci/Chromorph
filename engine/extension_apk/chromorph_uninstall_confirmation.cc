// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_uninstall_confirmation.h"

#include <utility>

#include "base/functional/bind.h"
#include "base/location.h"
#include "extensions/browser/extension_registry.h"
#include "base/task/single_thread_task_runner.h"

namespace chromorph {

void ConfirmExtensionUninstall(
    content::BrowserContext* browser_context,
    std::vector<extensions::ExtensionId> extension_ids,
    base::OnceCallback<void(bool)> callback) {
  auto* registry = extensions::ExtensionRegistry::Get(browser_context);
  std::vector<scoped_refptr<const extensions::Extension>> targets;
  for (const auto& id : extension_ids) {
    const auto* target = registry ? registry->GetInstalledExtension(id) : nullptr;
    if (!target || target->location() != extensions::mojom::ManifestLocation::kInternal) {
      base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
          FROM_HERE, base::BindOnce(std::move(callback), false));
      return;
    }
    targets.emplace_back(target);
  }
  org::chromorph::extension_runtime::RequestExtensionConfirmation(
      browser_context, {}, "remove", std::move(targets), std::move(callback));
}

}  // namespace chromorph
