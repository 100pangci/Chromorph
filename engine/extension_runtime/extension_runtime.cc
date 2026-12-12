// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "engine/extension_runtime/extension_runtime.h"

#include <algorithm>

#include "aidl/org/chromium/base/IApkInfo.h"
#include "base/android/apk_info.h"
#include "base/android/jni_android.h"
#include "base/at_exit.h"
#include "base/command_line.h"
#include "base/feature_list.h"
#include "base/files/file.h"
#include "base/files/file_path.h"
#include "base/files/memory_mapped_file.h"
#include "base/i18n/icu_util.h"
#include "base/no_destructor.h"
#include "chrome/common/chrome_version.h"
#include "chrome/common/extensions/chrome_extensions_client.h"
#include "chrome/grit/branded_strings.h"
#include "chrome/grit/common_resources.h"
#include "extensions/common/constants.h"
#include "extensions/common/extension.h"
#include "extensions/common/file_util.h"
#include "extensions/common/mojom/manifest.mojom-shared.h"
#include "extensions/common/permissions/permissions_data.h"
#include "extensions/common/url_pattern_set.h"
#include "extensions/grit/extensions_resources.h"
#include "extensions/strings/grit/extensions_strings.h"
#include "ui/base/resource/data_pack.h"
#include "ui/base/resource/resource_bundle.h"
#include "url/url_util.h"

namespace {

class ExtensionCore {
 public:
  ExtensionCore(const base::FilePath& icu_path,
                const base::FilePath& resource_path)
      : icu_path_(icu_path), resource_path_(resource_path) {
    base::File icu_data(icu_path, base::File::FLAG_OPEN | base::File::FLAG_READ);
    if (!icu_data.IsValid() || !resource_data_.Initialize(resource_path)) {
      return;
    }
    ui::DataPack pack(ui::kScaleFactorNone);
    if (!pack.LoadFromBuffer(resource_data_.bytes()) ||
        !pack.HasResource(IDR_EXTENSION_API_FEATURES) ||
        !pack.HasResource(IDR_CHROME_EXTENSION_API_FEATURES) ||
        !pack.HasResource(IDS_PRODUCT_NAME) ||
        !pack.HasResource(IDS_EXTENSION_MANIFEST_UNREADABLE) ||
        !pack.HasResource(IDS_EXTENSION_MANIFEST_INVALID)) {
      return;
    }

    base::CommandLine::Init(0, nullptr);
    base::FeatureList::InitInstance({}, {});
    if (!base::android::IsJavaAvailable()) {
      // 无 APK 的冒烟进程仍需让 Chromium 以自身版本验证 manifest。
      // 留空包名和签名，编译期版本不代表官方 Chrome 的制品身份。
      IApkInfo process_info;
      process_info.packageVersionName = CHROME_VERSION_STRING;
      base::android::apk_info::Set(process_info);
    }
    if (!base::i18n::InitializeICUWithFileDescriptor(
            icu_data.TakePlatformFile(),
            base::MemoryMappedFile::Region::kWholeFile)) {
      return;
    }

    // 同一只读映射提供 schema 及当前冒烟语言的诊断字符串。
    ui::ResourceBundle::InitSharedInstanceWithBuffer(resource_data_.bytes(),
                                                     ui::kScaleFactorNone);
    ui::ResourceBundle::GetSharedInstance().AddDataPackFromBuffer(
        resource_data_.bytes(), ui::kScaleFactorNone);

    // URL 规范化只需要标准 scheme。导航、资源授权及 renderer 绑定由各自的 embedder 负责。
    url::AddStandardScheme(extensions::kExtensionScheme, url::SCHEME_WITH_HOST);
    url::LockSchemeRegistries();
    extensions::ExtensionsClient::Set(&client_);
    ready_ = true;
  }

  bool IsReadyFor(const base::FilePath& icu_path,
                  const base::FilePath& resource_path) const {
    return ready_ && icu_path_ == icu_path && resource_path_ == resource_path;
  }

 private:
  base::AtExitManager at_exit_;
  extensions::ChromeExtensionsClient client_;
  const base::FilePath icu_path_;
  const base::FilePath resource_path_;
  base::MemoryMappedFile resource_data_;
  bool ready_ = false;
};

}  // namespace

int ChromorphInspectManifest(const char* icu_path,
                            const char* resource_path,
                            const char* extension_dir,
                            ChromorphManifestInfo* info) {
  if (!info) {
    return CHROMORPH_MANIFEST_INVALID_ARGUMENT;
  }
  *info = {};
  if (!icu_path || !resource_path || !extension_dir) {
    return CHROMORPH_MANIFEST_INVALID_ARGUMENT;
  }
  const base::FilePath icu(icu_path);
  const base::FilePath resources(resource_path);
  const base::FilePath directory(extension_dir);
  if (!icu.IsAbsolute() || !resources.IsAbsolute() || !directory.IsAbsolute() ||
      icu.ReferencesParent() || resources.ReferencesParent() ||
      directory.ReferencesParent()) {
    return CHROMORPH_MANIFEST_INVALID_ARGUMENT;
  }

  static const base::NoDestructor<ExtensionCore> core(icu, resources);
  if (!core->IsReadyFor(icu, resources)) {
    return CHROMORPH_MANIFEST_INIT_FAILED;
  }

  std::u16string error;
  auto extension = extensions::file_util::LoadExtension(
      directory, extensions::mojom::ManifestLocation::kUnpacked,
      extensions::Extension::NO_FLAGS, &error);
  if (!extension || extension->id().size() != sizeof(info->extension_id) - 1) {
    return CHROMORPH_MANIFEST_REJECTED;
  }

  std::ranges::copy(extension->id(), info->extension_id);
  info->manifest_version = extension->manifest_version();
  const auto& declared = extension->permissions_data()->active_permissions();
  info->requests_storage = declared.HasAPIPermission("storage");
  info->explicit_host_count = declared.explicit_hosts().size();
  return CHROMORPH_MANIFEST_OK;
}
