// Copyright 2025 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/extension_browser_client.h"
#include "engine/extension_apk/chromorph_tabs_query.h"

#include <utility>

#include "base/command_line.h"
#include "base/posix/global_descriptors.h"
#include "build/build_config.h"
#include "components/embedder_support/user_agent_utils.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/render_process_host.h"
#include "content/public/browser/security_principal.h"
#include "content/public/browser/service_worker_version_base_info.h"
#include "content/public/browser/site_instance.h"
#include "content/public/browser/web_contents.h"
#include "content/public/common/child_process_id.h"
#include "content/public/common/url_constants.h"
#include "engine/extension_apk/chromorph_extension_web_contents_observer.h"
#include "engine/extension_apk/extension_browser_main_parts.h"
#include "engine/extension_apk/extension_descriptors.h"
#include "extensions/browser/api/web_request/extension_web_request_event_router.h"
#include "extensions/browser/event_router.h"
#include "extensions/browser/extension_protocols.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_web_contents_observer.h"
#include "extensions/browser/extensions_browser_client.h"
#include "extensions/browser/process_map.h"
#include "extensions/browser/renderer_startup_helper.h"
#include "extensions/browser/service_worker/service_worker_host.h"
#include "extensions/common/constants.h"
#include "extensions/common/extension.h"
#include "extensions/common/mojom/event_router.mojom.h"
#include "extensions/common/mojom/renderer_host.mojom.h"
#include "extensions/common/mojom/service_worker_host.mojom.h"
#include "extensions/common/mojom/web_request_host.mojom.h"
#include "services/service_manager/public/cpp/binder_registry.h"
#include "third_party/blink/public/common/associated_interfaces/associated_interface_registry.h"
#include "url/gurl.h"
#include "url/url_constants.h"

#if defined(CHROMORPH_TEST_DEVTOOLS)
#include "content/public/browser/devtools_manager_delegate.h"
#endif

namespace chromorph {

#if defined(CHROMORPH_TEST_DEVTOOLS)
std::unique_ptr<content::DevToolsManagerDelegate>
ExtensionBrowserClient::CreateDevToolsManagerDelegate() {
  return std::make_unique<content::DevToolsManagerDelegate>();
}
#endif

ExtensionBrowserClient::ExtensionBrowserClient() = default;

ExtensionBrowserClient::~ExtensionBrowserClient() = default;

// Use this Chromium build's own UA reduction, platform and brand list.
// Never copy the host's version, account state or client hints over IPC.
std::string ExtensionBrowserClient::GetUserAgent() {
  return embedder_support::GetUserAgent();
}

blink::UserAgentMetadata ExtensionBrowserClient::GetUserAgentMetadata() {
  return embedder_support::GetUserAgentMetadata();
}

void ExtensionBrowserClient::CreateThrottlesForNavigation(
    content::NavigationThrottleRegistry& registry) {
  ContentBrowserClient::CreateThrottlesForNavigation(registry);
  RestrictDocumentNavigation(registry);
}

void ExtensionBrowserClient::CreateThrottlesForCommitWithoutUrlLoader(
    content::NavigationThrottleRegistry& registry) {
  ContentBrowserClient::CreateThrottlesForCommitWithoutUrlLoader(registry);
  RestrictDocumentNavigation(registry);
}

std::unique_ptr<content::BrowserMainParts>
ExtensionBrowserClient::CreateBrowserMainParts(bool is_integration_test) {
  return std::make_unique<ExtensionBrowserMainParts>();
}

bool ExtensionBrowserClient::IsHandledURL(const GURL& url) {
  if (!url.is_valid()) {
    return true;
  }
  // Mirrors the schemes ProfileIOData::IsHandledProtocol() treats as
  // internally handled. In particular chrome-extension:// must be listed here
  // so that ChildProcessSecurityPolicy does not classify extension requests as
  // external protocol launches.
  return url.SchemeIs(extensions::kExtensionScheme) ||
         url.SchemeIs(url::kHttpScheme) || url.SchemeIs(url::kHttpsScheme) ||
         url.SchemeIs(url::kWsScheme) || url.SchemeIs(url::kWssScheme) ||
         url.SchemeIs(url::kFileScheme) || url.SchemeIs(url::kDataScheme) ||
         url.SchemeIs(url::kBlobScheme) ||
         url.SchemeIs(url::kFileSystemScheme) ||
         url.SchemeIs(url::kAboutScheme) ||
         url.SchemeIs(content::kChromeNativeScheme) ||
         url.SchemeIs("chrome-search") || url.SchemeIs("chrome-distiller") ||
         url.SchemeIs(content::kAndroidAppScheme) ||
         url.SchemeIs(url::kContentScheme);
}

mojo::PendingRemote<network::mojom::URLLoaderFactory>
ExtensionBrowserClient::CreateNonNetworkNavigationURLLoaderFactory(
    const std::string& scheme,
    content::FrameTreeNodeId frame_tree_node_id) {
  if (scheme != extensions::kExtensionScheme) {
    return mojo::PendingRemote<network::mojom::URLLoaderFactory>();
  }
  content::WebContents* web_contents =
      content::WebContents::FromFrameTreeNodeId(frame_tree_node_id);
  if (!web_contents) {
    return mojo::PendingRemote<network::mojom::URLLoaderFactory>();
  }
  return extensions::CreateExtensionNavigationURLLoaderFactory(
      web_contents->GetBrowserContext(), /*is_web_view_request=*/false);
}

void ExtensionBrowserClient::
    RegisterNonNetworkWorkerMainResourceURLLoaderFactories(
        content::BrowserContext* browser_context,
        const std::optional<url::Origin>& request_initiator,
        network::mojom::RequestDestination request_destination,
        NonNetworkURLLoaderFactoryMap* factories) {
  if (!browser_context) {
    return;
  }
  factories->emplace(
      extensions::kExtensionScheme,
      extensions::CreateExtensionWorkerMainResourceURLLoaderFactory(
          browser_context, request_initiator));
}

void ExtensionBrowserClient::
    RegisterNonNetworkServiceWorkerUpdateURLLoaderFactories(
        content::BrowserContext* browser_context,
        NonNetworkURLLoaderFactoryMap* factories) {
  if (!browser_context) {
    return;
  }
  factories->emplace(
      extensions::kExtensionScheme,
      extensions::CreateExtensionServiceWorkerScriptURLLoaderFactory(
          browser_context));
}

void ExtensionBrowserClient::RegisterNonNetworkSubresourceURLLoaderFactories(
    int render_process_id,
    int render_frame_id,
    const std::optional<url::Origin>& request_initiator_origin,
    NonNetworkURLLoaderFactoryMap* factories) {
  content::RenderProcessHost* render_process_host =
      content::RenderProcessHost::FromID(render_process_id);
  if (!render_process_host || !render_process_host->GetBrowserContext()) {
    return;
  }
  factories->emplace(
      extensions::kExtensionScheme,
      extensions::CreateExtensionURLLoaderFactory(
          content::ChildProcessId::FromUnsafeValue(render_process_id),
          render_frame_id));
}

void ExtensionBrowserClient::OnWebContentsCreated(
    content::WebContents* web_contents) {
  if (extensions::ExtensionsBrowserClient* client =
          extensions::ExtensionsBrowserClient::Get()) {
    client->CreateExtensionWebContentsObserver(web_contents);
  }
}

void ExtensionBrowserClient::SiteInstanceGotProcessAndSite(
    content::SiteInstance* site_instance) {
  // Ports ChromeContentBrowserClientExtensionsPart::SiteInstanceGotProcessAndSite:
  // the extensions ProcessMap is what lets the browser-side ServiceWorkerHost
  // and extension message/event plumbing accept messages from a renderer.
  // Without this entry, an extension service worker starts in the renderer but
  // its mojom::ServiceWorkerHost initialization is dropped by the browser.
  content::BrowserContext* context =
      site_instance->GetProcess()->GetBrowserContext();
  const content::SecurityPrincipal& principal =
      site_instance->GetSecurityPrincipal();
  if (!principal.SchemeIs(extensions::kExtensionScheme)) {
    return;
  }

  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(context);
  if (!registry) {
    return;
  }
  const extensions::Extension* extension = registry->enabled_extensions().GetByID(
      extensions::ExtensionId(principal.GetHost()));
  if (!extension) {
    return;
  }

  // Sandboxed documents and guests do not receive extension API access, so
  // they must not be classified as extension processes.
  if (principal.IsSandboxed() || principal.IsGuest()) {
    return;
  }

  extensions::ProcessMap::Get(context)->Insert(
      extension->id(), site_instance->GetProcess()->GetID());
}

bool ExtensionBrowserClient::DoesSiteRequireDedicatedProcess(
    content::BrowserContext* browser_context,
    const GURL& effective_site_url) {
  // Mirrors ChromeContentBrowserClientExtensionsPart: every enabled extension
  // gets its own process, so two extensions can never share a renderer and make
  // the process-id-keyed ProcessMap ambiguous.
  if (!browser_context) {
    return false;
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(browser_context);
  if (!registry) {
    return false;
  }
  return registry->enabled_extensions().GetExtensionOrAppByURL(
             effective_site_url) != nullptr;
}

bool ExtensionBrowserClient::IsSuitableHost(
    content::RenderProcessHost* process_host,
    const content::SecurityPrincipal& security_principal) {
  // Mirrors ChromeContentBrowserClientExtensionsPart::IsSuitableHost. This
  // prevents an enabled extension from reusing a renderer that is not registered
  // for it, and prevents non-extension principals from reusing a renderer that
  // already serves an extension.
  content::BrowserContext* context = process_host->GetBrowserContext();
  if (!context) {
    return true;
  }
  extensions::ExtensionRegistry* registry =
      extensions::ExtensionRegistry::Get(context);
  extensions::ProcessMap* process_map = extensions::ProcessMap::Get(context);
  if (!registry || !process_map) {
    return true;
  }

  const extensions::Extension* extension = nullptr;
  if (security_principal.SchemeIs(extensions::kExtensionScheme)) {
    extension = registry->enabled_extensions().GetByID(
        extensions::ExtensionId(security_principal.GetHost()));
  }

  if (extension &&
      !process_map->Contains(extension->id(), process_host->GetID())) {
    return false;
  }
  if (!extension && process_map->Contains(process_host->GetID())) {
    return false;
  }
  return true;
}

void ExtensionBrowserClient::ExposeInterfacesToRenderer(
    service_manager::BinderRegistry* registry,
    blink::AssociatedInterfaceRegistry* associated_registry,
    content::RenderProcessHost* render_process_host) {
  // Mirrors ChromeContentBrowserClientExtensionsPart: extension renderers get
  // the renderer-side extension host and webRequest host interfaces. The
  // EventRouter and ServiceWorkerHost interfaces are exposed per frame and per
  // service worker instead.
  content::ChildProcessId process_id = render_process_host->GetID();
  associated_registry->AddInterface<extensions::mojom::RendererHost>(
      base::BindRepeating(&extensions::RendererStartupHelper::BindForRenderer,
                          process_id));
  associated_registry->AddInterface<extensions::mojom::WebRequestHost>(
      base::BindRepeating(
          &extensions::WebRequestEventRouter::BindForRenderer, process_id));
}

void ExtensionBrowserClient::
    RegisterAssociatedInterfaceBindersForServiceWorker(
        const content::ServiceWorkerVersionBaseInfo&
            service_worker_version_info,
        blink::AssociatedInterfaceRegistry& associated_registry) {
  if (!service_worker_version_info.process_id) {
    return;
  }
  content::ChildProcessId process_id =
      service_worker_version_info.process_id;
  associated_registry.AddInterface<extensions::mojom::RendererHost>(
      base::BindRepeating(&extensions::RendererStartupHelper::BindForRenderer,
                          process_id));
  associated_registry.AddInterface<extensions::mojom::ServiceWorkerHost>(
      base::BindRepeating(&extensions::ServiceWorkerHost::BindReceiver,
                          process_id));
  associated_registry.AddInterface<extensions::mojom::WebRequestHost>(
      base::BindRepeating(
          &extensions::WebRequestEventRouter::BindForRenderer, process_id));
  associated_registry.AddInterface<extensions::mojom::EventRouter>(
      base::BindRepeating(&extensions::EventRouter::BindForRenderer,
                          process_id));
}

void ExtensionBrowserClient::
    RegisterAssociatedInterfaceBindersForRenderFrameHost(
        content::RenderFrameHost& render_frame_host,
        blink::AssociatedInterfaceRegistry& associated_registry) {
  content::ChildProcessId process_id =
      render_frame_host.GetProcess()->GetID();
  associated_registry.AddInterface<extensions::mojom::RendererHost>(
      base::BindRepeating(&extensions::RendererStartupHelper::BindForRenderer,
                          process_id));
  associated_registry.AddInterface<extensions::mojom::EventRouter>(
      base::BindRepeating(&extensions::EventRouter::BindForRenderer,
                          process_id));
  // Extension pages send ordinary chrome.* API requests through the
  // per-frame LocalFrameHost. ExtensionWebContentsObserver owns the matching
  // ExtensionFrameHost, but the associated interface must be bound explicitly,
  // exactly as ChromeContentBrowserClient does.
  associated_registry.AddInterface<extensions::mojom::LocalFrameHost>(
      base::BindRepeating(
          [](content::RenderFrameHost* render_frame_host,
             mojo::PendingAssociatedReceiver<
                 extensions::mojom::LocalFrameHost> receiver) {
            extensions::ExtensionWebContentsObserver::BindLocalFrameHost(
                std::move(receiver), render_frame_host);
          },
          &render_frame_host));
}

bool ExtensionBrowserClient::
    ShouldServiceWorkerInheritPolicyContainerFromCreator(const GURL& url) {
  return url.SchemeIsLocal() || url.SchemeIs(extensions::kExtensionScheme);
}

#if BUILDFLAG(IS_ANDROID)
void ExtensionBrowserClient::GetAdditionalMappedFilesForChildProcess(
    const base::CommandLine& command_line,
    int child_process_id,
    content::PosixFileDescriptorInfo* mappings) {
  base::GlobalDescriptors* descriptors =
      base::GlobalDescriptors::GetInstance();
  int pak_fd = descriptors->MaybeGet(kExtensionRuntimePakDescriptor);
  if (pak_fd < 0) {
    return;
  }
  mappings->ShareWithRegion(
      kExtensionRuntimePakDescriptor, pak_fd,
      descriptors->GetRegion(kExtensionRuntimePakDescriptor));
  int locale_fd = descriptors->MaybeGet(kExtensionLocalePakDescriptor);
  if (locale_fd >= 0) {
    mappings->ShareWithRegion(kExtensionLocalePakDescriptor, locale_fd,
                              descriptors->GetRegion(kExtensionLocalePakDescriptor));
  }
}
#endif

}  // namespace chromorph
