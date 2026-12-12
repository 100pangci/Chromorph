// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_uninstall_confirmation.h"

#include <utility>

#include "base/functional/bind.h"
#include "base/location.h"
#include "base/logging.h"
#include "base/task/single_thread_task_runner.h"

namespace chromorph {

void ConfirmExtensionUninstall(
    content::BrowserContext* browser_context,
    std::vector<extensions::ExtensionId> extension_ids,
    base::OnceCallback<void(bool)> callback) {
  // Never auto-confirm an uninstall: without the host-owned confirmation UI
  // the request is reported as cancelled. The ids are logged only as a count
  // so no installed-extension data leaks into logs.
  LOG(WARNING) << "Chromorph uninstall confirmation UI is not connected; "
               << "failing closed for " << extension_ids.size()
               << " extension(s)";
  base::SingleThreadTaskRunner::GetCurrentDefault()->PostTask(
      FROM_HERE, base::BindOnce(std::move(callback), false));
}

}  // namespace chromorph
