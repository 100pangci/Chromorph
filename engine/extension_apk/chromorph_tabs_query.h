// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_TABS_QUERY_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_TABS_QUERY_H_

#include <cstdint>
#include <string>

class ExtensionFunctionRegistry;

namespace chromorph {
void RegisterTabsQuery(ExtensionFunctionRegistry* registry);
void CompleteTabsQuery(int64_t request_id, const std::string& result);
void CancelTabsQueries();
}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_TABS_QUERY_H_
