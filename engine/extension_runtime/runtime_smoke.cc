// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include <dlfcn.h>
#include <inttypes.h>
#include <stdio.h>

#include "engine/extension_runtime/extension_runtime.h"

int main(int argc, char** argv) {
  if (argc != 5) {
    fputs("用法: chromorph_extension_runtime_smoke LIB ICU PAK EXTENSION_DIR\n",
          stderr);
    return CHROMORPH_MANIFEST_INVALID_ARGUMENT;
  }
  void* library = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!library) {
    fprintf(stderr, "加载运行时失败：%s\n", dlerror());
    return CHROMORPH_MANIFEST_INIT_FAILED;
  }
  auto inspect = reinterpret_cast<decltype(&ChromorphInspectManifest)>(
      dlsym(library, "ChromorphInspectManifest"));
  if (!inspect) {
    fprintf(stderr, "解析运行时出口失败：%s\n", dlerror());
    return CHROMORPH_MANIFEST_INIT_FAILED;
  }
  ChromorphManifestInfo info;
  const int status = inspect(argv[2], argv[3], argv[4], &info);
  if (status != CHROMORPH_MANIFEST_OK) {
    fprintf(stderr, "{\"status\":%d}\n", status);
    return status;
  }
  printf("{\"status\":0,\"extensionId\":\"%s\",\"manifestVersion\":%" PRIu32
         ",\"requestsStorage\":%s,\"explicitHostCount\":%" PRIu32 "}\n",
         info.extension_id, info.manifest_version,
         info.requests_storage ? "true" : "false", info.explicit_host_count);
  return CHROMORPH_MANIFEST_OK;
}
