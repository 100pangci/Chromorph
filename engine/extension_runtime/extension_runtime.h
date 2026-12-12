// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef ENGINE_EXTENSION_RUNTIME_EXTENSION_RUNTIME_H_
#define ENGINE_EXTENSION_RUNTIME_EXTENSION_RUNTIME_H_

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// 当前接口由运行时进程的主线程调用。路径指向运行时控制的文件。
enum ChromorphManifestStatus {
  CHROMORPH_MANIFEST_OK = 0,
  CHROMORPH_MANIFEST_INVALID_ARGUMENT = 1,
  CHROMORPH_MANIFEST_INIT_FAILED = 2,
  CHROMORPH_MANIFEST_REJECTED = 3,
};

struct ChromorphManifestInfo {
  char extension_id[33];
  uint32_t manifest_version;
  uint32_t requests_storage;
  uint32_t explicit_host_count;
};

// 分析暂存的 unpacked 源码。成功表示 Chromium 接受其 manifest 和文件，
// 路径派生的 ID 以及声明的权限均不构成安装授权。
__attribute__((visibility("default"))) int ChromorphInspectManifest(
    const char* icu_path,
    const char* resource_path,
    const char* extension_dir,
    struct ChromorphManifestInfo* info);

#ifdef __cplusplus
}  // extern "C"
#endif

#endif  // ENGINE_EXTENSION_RUNTIME_EXTENSION_RUNTIME_H_
