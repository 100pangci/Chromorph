// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_RENDERER_CLIENT_H_
#define ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_RENDERER_CLIENT_H_

#include <memory>

#include "content/public/renderer/content_renderer_client.h"

namespace extensions {
class ChromeExtensionsClient;
}

namespace chromorph {

class ChromorphExtensionsRendererClient;

// Renderer-side entry point for the standalone extension runtime. It installs
// the same global extension client as the browser process and forwards the
// extension-specific hooks from ContentRendererClient into
// extensions::ExtensionsRendererClient. Service workers run without a
// WebContents, so the worker-thread callbacks below are the important ones.
class ChromorphContentRendererClient : public content::ContentRendererClient {
 public:
  ChromorphContentRendererClient();
  ~ChromorphContentRendererClient() override;

  ChromorphContentRendererClient(const ChromorphContentRendererClient&) =
      delete;
  ChromorphContentRendererClient& operator=(
      const ChromorphContentRendererClient&) = delete;

  // content::ContentRendererClient:
  void RenderThreadStarted() override;
  void RenderFrameCreated(content::RenderFrame* render_frame) override;
  // Forward Blink's document lifecycle notifications into the upstream
  // ExtensionsRendererClient. This is the renderer-side entry point used by
  // ChromeContentRendererClient for native document_start/document_end/idle
  // content scripts. Keeping the forwarding here lets the standalone runtime
  // use the same ExtensionFrameHelper and ScriptInjectionManager path without
  // inventing a browser-side timing signal.
  void RunScriptsAtDocumentStart(content::RenderFrame* render_frame) override;
  void RunScriptsAtDocumentEnd(content::RenderFrame* render_frame) override;
  void RunScriptsAtDocumentIdle(content::RenderFrame* render_frame) override;
  void DidInitializeServiceWorkerContextOnWorkerThread(
      blink::WebServiceWorkerContextProxy* context_proxy,
      const GURL& service_worker_scope,
      const GURL& script_url) override;
  void WillEvaluateServiceWorkerOnWorkerThread(
      blink::WebServiceWorkerContextProxy* context_proxy,
      v8::Local<v8::Context> v8_context,
      int64_t service_worker_version_id,
      const GURL& service_worker_scope,
      const GURL& script_url,
      const blink::ServiceWorkerToken& service_worker_token) override;
  void DidStartServiceWorkerContextOnWorkerThread(
      int64_t service_worker_version_id,
      const GURL& service_worker_scope,
      const GURL& script_url,
      const blink::ServiceWorkerToken& service_worker_token) override;
  void WillDestroyServiceWorkerContextOnWorkerThread(
      v8::Local<v8::Context> context,
      int64_t service_worker_version_id,
      const GURL& service_worker_scope,
      const GURL& script_url,
      const blink::ServiceWorkerToken& service_worker_token) override;

 private:
  std::unique_ptr<extensions::ChromeExtensionsClient> extensions_client_;
  std::unique_ptr<ChromorphExtensionsRendererClient>
      extensions_renderer_client_;
};

}  // namespace chromorph

#endif  // ENGINE_EXTENSION_APK_CHROMORPH_CONTENT_RENDERER_CLIENT_H_
