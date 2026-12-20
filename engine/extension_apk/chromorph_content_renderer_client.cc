// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_content_renderer_client.h"

#include <utility>

#include "base/logging.h"
#include "chrome/common/extensions/chrome_extensions_client.h"
#include "chrome/renderer/extensions/api/extension_hooks_delegate.h"
#include "chrome/renderer/extensions/api/tabs_hooks_delegate.h"
#include "content/public/renderer/render_frame.h"
#include "content/public/renderer/render_frame_observer.h"
#include "engine/extension_apk/chromorph_extensions_renderer_client.h"
#include "extensions/common/extensions_client.h"
#include "extensions/common/user_scripts_availability.h"
#include "extensions/renderer/api/core_extensions_renderer_api_provider.h"
#include "extensions/renderer/bindings/api_bindings_system.h"
#include "extensions/renderer/dispatcher.h"
#include "extensions/renderer/extensions_renderer_client.h"
#include "extensions/renderer/native_extension_bindings_system.h"
#include "services/service_manager/public/cpp/binder_registry.h"

namespace chromorph {
namespace {

// Keep all core bindings. Only extract the product-layer renderer hooks
// whose browser-side service is linked into this runtime.
class RendererAPIProvider final
    : public extensions::CoreExtensionsRendererAPIProvider {
 public:
  void AddBindingsSystemHooks(
      extensions::Dispatcher* dispatcher,
      extensions::NativeExtensionBindingsSystem* system) const override {
    CoreExtensionsRendererAPIProvider::AddBindingsSystemHooks(dispatcher, system);
    system->api_system()->RegisterHooksDelegate(
        "extension", std::make_unique<extensions::ExtensionHooksDelegate>(
                         system->messaging_service()));
    system->api_system()->RegisterHooksDelegate(
        "tabs", std::make_unique<extensions::TabsHooksDelegate>(
                    system->messaging_service()));
  }
};

// ExtensionsRendererClient::RenderFrameCreated() installs Mojo bindings whose
// lifetime must match the RenderFrame. Chrome keeps these bindings in a
// per-frame observer's BinderRegistry; do the same rather than sharing one
// registry between frames, which would make later frames replace earlier
// bindings.
class ChromorphRenderFrameRegistry : public content::RenderFrameObserver {
 public:
  explicit ChromorphRenderFrameRegistry(content::RenderFrame* render_frame)
      : content::RenderFrameObserver(render_frame) {}

  ChromorphRenderFrameRegistry(const ChromorphRenderFrameRegistry&) = delete;
  ChromorphRenderFrameRegistry& operator=(const ChromorphRenderFrameRegistry&) =
      delete;

  ~ChromorphRenderFrameRegistry() override = default;

  // content::RenderFrameObserver:
  void OnDestruct() override { delete this; }

  service_manager::BinderRegistry* registry() { return &registry_; }

 private:
  service_manager::BinderRegistry registry_;
};

}  // namespace

ChromorphContentRendererClient::ChromorphContentRendererClient() {
  // ExtensionsClient must be installed before any manifest or permission is
  // parsed. Renderer processes reach this constructor before
  // PostEarlyInitialization(), so the renderer client owns the client object.
  extensions_client_ = std::make_unique<extensions::ChromeExtensionsClient>();
  // Mirror ScopedChromeExtensionsClient before providers cache the feature.
  // The native check is scoped to the context and extension, defaulting to
  // denied until UserScriptManager has supplied the user's decision.
  extensions_client_->SetFeatureDelegatedAvailabilityCheckMap(
      extensions::user_scripts_availability::CreateAvailabilityCheckMap());
  extensions::ExtensionsClient::Set(extensions_client_.get());

  extensions_renderer_client_ =
      std::make_unique<ChromorphExtensionsRendererClient>();
}

ChromorphContentRendererClient::~ChromorphContentRendererClient() = default;

void ChromorphContentRendererClient::RenderThreadStarted() {
  extensions_renderer_client_->AddAPIProvider(
      std::make_unique<RendererAPIProvider>());
  extensions_renderer_client_->RenderThreadStarted();
}

void ChromorphContentRendererClient::RenderFrameCreated(
    content::RenderFrame* render_frame) {
  auto* frame_registry = new ChromorphRenderFrameRegistry(render_frame);
  extensions_renderer_client_->RenderFrameCreated(render_frame,
                                                  frame_registry->registry());
}

void ChromorphContentRendererClient::RunScriptsAtDocumentStart(
    content::RenderFrame* render_frame) {
  // The callback is synchronous on Blink's parser lifecycle. Do not route it
  // through the browser or a task runner, since that would run after the page
  // has already started parsing. The upstream dispatcher performs the real
  // permission, world and document checks.
  extensions_renderer_client_->RunScriptsAtDocumentStart(render_frame);
  // `render_frame` may be destroyed by an extension script.
}

void ChromorphContentRendererClient::RunScriptsAtDocumentEnd(
    content::RenderFrame* render_frame) {
  extensions_renderer_client_->RunScriptsAtDocumentEnd(render_frame);
  // `render_frame` may be destroyed by an extension script.
}

void ChromorphContentRendererClient::RunScriptsAtDocumentIdle(
    content::RenderFrame* render_frame) {
  extensions_renderer_client_->RunScriptsAtDocumentIdle(render_frame);
  // `render_frame` may be destroyed by an extension script.
}

void ChromorphContentRendererClient::
    DidInitializeServiceWorkerContextOnWorkerThread(
        blink::WebServiceWorkerContextProxy* context_proxy,
        const GURL& service_worker_scope,
        const GURL& script_url) {
  auto* dispatcher = extensions_renderer_client_->dispatcher();
  if (!dispatcher) {
    return;
  }
  dispatcher->DidInitializeServiceWorkerContextOnWorkerThread(
      context_proxy, service_worker_scope, script_url);
}

void ChromorphContentRendererClient::WillEvaluateServiceWorkerOnWorkerThread(
    blink::WebServiceWorkerContextProxy* context_proxy,
    v8::Local<v8::Context> v8_context,
    int64_t service_worker_version_id,
    const GURL& service_worker_scope,
    const GURL& script_url,
    const blink::ServiceWorkerToken& service_worker_token) {
  auto* dispatcher = extensions_renderer_client_->dispatcher();
  if (!dispatcher) {
    return;
  }
  dispatcher->WillEvaluateServiceWorkerOnWorkerThread(
      context_proxy, v8_context, service_worker_version_id,
      service_worker_scope, script_url, service_worker_token);
}

void ChromorphContentRendererClient::
    DidStartServiceWorkerContextOnWorkerThread(
        int64_t service_worker_version_id,
        const GURL& service_worker_scope,
        const GURL& script_url,
        const blink::ServiceWorkerToken& service_worker_token) {
  auto* dispatcher = extensions_renderer_client_->dispatcher();
  if (!dispatcher) {
    return;
  }
  dispatcher->DidStartServiceWorkerContextOnWorkerThread(
      service_worker_version_id, service_worker_scope, script_url,
      service_worker_token);
}

void ChromorphContentRendererClient::
    WillDestroyServiceWorkerContextOnWorkerThread(
        v8::Local<v8::Context> context,
        int64_t service_worker_version_id,
        const GURL& service_worker_scope,
        const GURL& script_url,
        const blink::ServiceWorkerToken& service_worker_token) {
  auto* dispatcher = extensions_renderer_client_->dispatcher();
  if (!dispatcher) {
    return;
  }
  dispatcher->WillDestroyServiceWorkerContextOnWorkerThread(
      context, service_worker_version_id, service_worker_scope, script_url,
      service_worker_token);
}

}  // namespace chromorph
