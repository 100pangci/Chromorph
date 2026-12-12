// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_BROWSER_CONTEXT_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_BROWSER_CONTEXT_H_

#include <memory>

#include "base/files/file_path.h"
#include "content/public/browser/browser_context.h"

class SimpleFactoryKey;

namespace chromorph {

// A minimal, on-the-record BrowserContext that hosts the Chromium extensions
// runtime inside the official Chrome process. It intentionally implements only
// the surface required by the extension system: no downloads, no guests, no
// notifications and no storage-partition delegates.
class ChromorphBrowserContext : public content::BrowserContext {
 public:
  explicit ChromorphBrowserContext(const base::FilePath& path);

  ChromorphBrowserContext(const ChromorphBrowserContext&) = delete;
  ChromorphBrowserContext& operator=(const ChromorphBrowserContext&) = delete;

  ~ChromorphBrowserContext() override;

  // content::BrowserContext:
  base::FilePath GetPath() const override;
  std::unique_ptr<content::ZoomLevelDelegate> CreateZoomLevelDelegate(
      const base::FilePath& partition_path) override;
  bool IsOffTheRecord() override;
  content::DownloadManagerDelegate* GetDownloadManagerDelegate() override;
  content::BrowserPluginGuestManager* GetGuestManager() override;
  storage::SpecialStoragePolicy* GetSpecialStoragePolicy() override;
  content::PlatformNotificationService* GetPlatformNotificationService() override;
  content::PushMessagingService* GetPushMessagingService() override;
  content::StorageNotificationService* GetStorageNotificationService() override;
  content::SSLHostStateDelegate* GetSSLHostStateDelegate() override;
  content::PermissionControllerDelegate* GetPermissionControllerDelegate()
      override;
  content::ReduceAcceptLanguageControllerDelegate*
  GetReduceAcceptLanguageControllerDelegate() override;
  content::ClientHintsControllerDelegate* GetClientHintsControllerDelegate()
      override;
  content::BackgroundFetchDelegate* GetBackgroundFetchDelegate() override;
  content::BackgroundSyncController* GetBackgroundSyncController() override;
  content::BrowsingDataRemoverDelegate* GetBrowsingDataRemoverDelegate()
      override;

 private:
  const base::FilePath path_;
  std::unique_ptr<SimpleFactoryKey> key_;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_BROWSER_CONTEXT_H_
