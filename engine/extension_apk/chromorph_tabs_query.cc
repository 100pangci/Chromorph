// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

// Adapted from TabsCreateFunction, TabsGetCurrentFunction, TabsQueryFunction,
// WindowsGetCurrentFunction, ExtensionTabUtil
// and WebNavigationGetAllFramesFunction. Only the authenticated Chrome host
// can enumerate the actual window, TabModel and frame tree.
#include "engine/extension_apk/chromorph_tabs_query.h"

#include <algorithm>
#include <map>
#include <optional>
#include <set>
#include <type_traits>
#include <utility>
#include <vector>

#include "base/android/jni_android.h"
#include "base/android/jni_string.h"
#include "base/functional/bind.h"
#include "base/json/json_reader.h"
#include "base/no_destructor.h"
#include "base/supports_user_data.h"
#include "base/task/sequenced_task_runner.h"
#include "base/time/time.h"
#include "base/unguessable_token.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/navigation_handle.h"
#include "content/public/browser/navigation_throttle.h"
#include "content/public/browser/navigation_throttle_registry.h"
#include "content/public/browser/web_contents.h"
#include "extensions/browser/view_type_utils.h"
#include "extensions/buildflags/buildflags.h"
#include "extensions/common/mojom/view_type.mojom.h"
#include "base/strings/pattern.h"
#include "base/strings/utf_string_conversions.h"
#include "chrome/common/extensions/api/tabs.h"
#include "chrome/common/extensions/api/web_navigation.h"
#include "chrome/common/extensions/api/windows.h"
#include "extensions/browser/extension_api_frame_id_map.h"
#include "extensions/browser/extension_function.h"
#include "extensions/browser/extension_function_registry.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_util.h"
#include "extensions/common/extension.h"
#include "extensions/common/mojom/api_permission_id.mojom-shared.h"
#include "extensions/common/manifest_handlers/options_page_info.h"
#include "extensions/common/permissions/permissions_data.h"
#include "extensions/common/url_pattern_set.h"
#include "engine/extension_apk/extension_runtime_jni_headers/ExtensionRuntimeService_jni.h"

namespace chromorph {
namespace {

namespace tabs = extensions::api::tabs;
namespace windows = extensions::api::windows;
namespace frames = extensions::api::web_navigation::GetAllFrames;
namespace one_frame = extensions::api::web_navigation::GetFrame;
namespace types = extensions::api::extension_types;
using Reply = base::OnceCallback<void(const std::string&)>;
using Pending = std::map<int64_t, Reply>;
constexpr char kUnavailable[] = "A live Chrome tab model is unavailable.";

// UI sequence only. Never reuse an ID across profile teardown.
Pending& Queries() {
  static base::NoDestructor<Pending> pending;
  return *pending;
}

int64_t NextQuery() {
  static int64_t next_id = 0;
  return ++next_id;
}

using Tickets = std::map<std::string, std::unique_ptr<ExtensionDocument>>;
Tickets& Documents() {
  static base::NoDestructor<Tickets> documents;
  return *documents;
}

constexpr char kDocumentKey[] = "chromorph.extensionDocument";

struct BoundDocument final : base::SupportsUserData::Data {
  explicit BoundDocument(const ExtensionDocument& document) : info(document) {}
  const ExtensionDocument info;
};

const ExtensionDocument* DocumentFor(content::WebContents* contents) {
  if (!contents) return nullptr;
  auto* data = static_cast<BoundDocument*>(contents->GetUserData(kDocumentKey));
  return data ? &data->info : nullptr;
}

bool IsExtensionPage(const extensions::Extension& owner, const GURL& url) {
  return url.is_valid() && url.SchemeIs("chrome-extension") &&
         !url.has_username() && !url.has_password() && url.path().size() > 1 &&
         owner.origin().IsSameOriginWith(url);
}

class DocumentThrottle final : public content::NavigationThrottle {
 public:
  explicit DocumentThrottle(content::NavigationThrottleRegistry& registry)
      : NavigationThrottle(registry) {}

  const char* GetNameForLogging() override { return "ExtensionDocumentThrottle"; }
  ThrottleCheckResult WillStartRequest() override { return CheckDestination(); }
  ThrottleCheckResult WillRedirectRequest() override { return CheckDestination(); }
  ThrottleCheckResult WillCommitWithoutUrlLoader() override { return CheckDestination(); }

 private:
  ThrottleCheckResult CheckDestination() {
    auto* contents = navigation_handle()->GetWebContents();
    const auto* document = DocumentFor(contents);
    auto* registry = extensions::ExtensionRegistry::Get(contents->GetBrowserContext());
    if (!document || !registry ||
        registry->enabled_extensions().GetByID(document->owner->id()) != document->owner.get() ||
        !IsExtensionPage(*document->owner, navigation_handle()->GetURL())) {
      return CANCEL_AND_IGNORE;
    }
    return PROCEED;
  }
};

using Created = base::OnceCallback<void(std::optional<base::DictValue>)>;

void DocumentCreated(base::WeakPtr<content::BrowserContext> context,
                     scoped_refptr<const extensions::Extension> owner,
                     std::string ticket,
                     GURL url,
                     int window,
                     int position,
                     Created callback,
                     const std::string& json) {
  auto row = base::JSONReader::ReadDict(json, base::JSON_PARSE_RFC);
  auto* registry = context ? extensions::ExtensionRegistry::Get(context.get()) : nullptr;
  if (!registry || registry->enabled_extensions().GetByID(owner->id()) != owner.get() ||
      !row || row->FindInt("id").value_or(-1) < 0 ||
      row->FindInt("windowId").value_or(-1) < 0 ||
      row->FindInt("index").value_or(-1) < 0 ||
      (window >= 0 && row->FindInt("windowId") != window) ||
      (position >= 0 && row->FindInt("index") != position) ||
      row->FindBool("incognito").value_or(true) ||
      !row->FindBool("active").value_or(false) || Documents().size() >= 32) {
    std::move(callback).Run(std::nullopt);
    return;
  }
  Documents()[ticket] = std::make_unique<ExtensionDocument>(
      std::move(owner), url, *row->FindInt("id"));
  base::SequencedTaskRunner::GetCurrentDefault()->PostDelayedTask(
      FROM_HERE, base::BindOnce([](std::string key) { Documents().erase(key); }, ticket),
      base::Seconds(15));
  row->Set("pendingUrl", url.spec());
  row->Set("status", "loading");
  std::move(callback).Run(std::move(row));
}

void RequestDocument(content::BrowserContext* context,
                     const extensions::Extension* owner,
                     const GURL& url,
                     int opener,
                     int window,
                     int position,
                     Created callback) {
  const std::string ticket = base::UnguessableToken::Create().ToString();
  const int64_t id = NextQuery();
  auto* registry = context ? extensions::ExtensionRegistry::Get(context) : nullptr;
  if (!registry || context->IsOffTheRecord() || !owner ||
      registry->enabled_extensions().GetByID(owner->id()) != owner ||
      !IsExtensionPage(*owner, url) || Queries().size() + Documents().size() >= 32 ||
      !::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::createHostTab(
          base::android::AttachCurrentThread(), id, ticket, opener, window, position)) {
    base::SequencedTaskRunner::GetCurrentDefault()->PostTask(
        FROM_HERE, base::BindOnce(std::move(callback), std::nullopt));
    return;
  }
  Queries().emplace(id, base::BindOnce(&DocumentCreated, context->GetWeakPtr(),
                                       base::WrapRefCounted(owner), ticket, url,
                                       window, position, std::move(callback)));
}

// Only the invoking extension may open its own packaged document. The request
// creates an actual regular Chrome tab; a runtime WebContents alone is not a tab.
class CreateDocumentFunction final : public ExtensionFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("tabs.create", TABS_CREATE)

  ResponseAction Run() override {
    auto params = tabs::Create::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    const auto& p = params->create_properties;
    if (!extension() || !p.url || !p.active.value_or(p.selected.value_or(true)) ||
        (p.index && (*p.index < 1 || !p.opener_tab_id)) ||
        p.pinned.value_or(false) || p.split_with_tab_id ||
        (p.opener_tab_id && *p.opener_tab_id < 0) ||
        (p.window_id && *p.window_id < 0 && *p.window_id != windows::WINDOW_ID_CURRENT)) {
      return RespondNow(Error("Only a foreground extension document is supported."));
    }
    const GURL url = extension()->url().Resolve(*p.url);
    if (!IsExtensionPage(*extension(), url)) {
      return RespondNow(Error("The destination must belong to this extension."));
    }
    RequestDocument(browser_context(), extension(), url,
                    p.opener_tab_id.value_or(-1), p.window_id.value_or(-1),
                    p.index.value_or(-1),
                    base::BindOnce(&CreateDocumentFunction::OnCreated, this));
    return RespondLater();
  }

 private:
  ~CreateDocumentFunction() override = default;
  void OnCreated(std::optional<base::DictValue> row) {
    if (!row) {
      Respond(Error(kUnavailable));
      return;
    }
    Respond(WithArguments(std::move(*row)));
  }
};

class HostSnapshotFunction : public ExtensionFunction {
 protected:
  ~HostSnapshotFunction() override = default;

  ResponseAction QueryCurrent() {
    auto* contents = GetSenderWebContents();
    const auto* document = DocumentFor(contents);
    if (!document || document->owner.get() != extension()) return RespondNow(NoArguments());
    current_tab_ = document->tab_id;
    return Request();
  }

  ResponseAction GetTab() {
    auto params = tabs::Get::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    if (params->tab_id < 0) return RespondNow(Error(kUnavailable));
    requested_tab_ = params->tab_id;
    return Request();
  }

  ResponseAction QueryTabs() {
    auto params = tabs::Query::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    query_ = std::move(params->query_info);
    // Match TabsQueryFunction::MatchesTab at the pinned revision. Android
    // builds ENABLE_EXTENSIONS_CORE without TabLifecycleUnitExternal. Upstream
    // omits all three lifecycle predicates there. Do not invent values for
    // discarded, frozen or autoDiscardable in the returned tab.
    if (!extension() || query_.audible || query_.muted || query_.highlighted ||
#if BUILDFLAG(ENABLE_EXTENSIONS)
        query_.frozen || query_.discarded || query_.auto_discardable ||
#endif
        query_.group_id || query_.split_view_id ||
        query_.status != tabs::TabStatus::kNone ||
        (query_.window_type != tabs::WindowType::kNone &&
         query_.window_type != tabs::WindowType::kNormal)) {
      return RespondNow(Error("Chrome cannot verify the requested tab filter."));
    }
    if (query_.url) {
      std::vector<std::string> patterns;
      if (query_.url->as_string) {
        patterns.push_back(*query_.url->as_string);
      } else if (query_.url->as_strings) {
        patterns.swap(*query_.url->as_strings);
      }
      std::string error;
      if (!urls_.Populate(patterns, URLPattern::SCHEME_ALL, true, &error)) {
        return RespondNow(Error(std::move(error)));
      }
    }
    return Request();
  }

  template <typename Params>
  ResponseAction QueryWindow() {
    auto params = Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    if (!extension()) {
      return RespondNow(Error(kUnavailable));
    }
    const auto& options = params->query_options;
    // WindowController treats a missing or empty type list as no filter.
    exclude_normal_ = options && options->window_types &&
        !options->window_types->empty() &&
        !std::ranges::contains(*options->window_types, windows::WindowType::kNormal);
    if constexpr (std::is_same_v<Params, windows::Get::Params>) {
      window_id_ = params->window_id;
    }
    all_windows_ = std::is_same_v<Params, windows::GetAll::Params>;
    return_window_ = true;
    populate_ = options && options->populate.value_or(false);
    return Request();
  }

  ResponseAction QueryFrames() {
    auto params = frames::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    return RequestFrameTree(params->details.tab_id);
  }

  ResponseAction QueryFrame() {
    auto params = one_frame::Params::Create(args());
    EXTENSION_FUNCTION_VALIDATE(params);
    const auto& details = params->details;
    if (details.document_id) {
      const auto document = extensions::ExtensionApiFrameIdMap::DocumentIdFromString(
          *details.document_id);
      if (!document) {
        return RespondNow(Error("Invalid documentId."));
      }
      // The host only attests a tree for a specific regular tab. Never
      // substitute the active tab for a global document lookup.
      if (!details.tab_id) {
        return RespondNow(Error("Global document lookup unavailable."));
      }
      document_filter_ = document.ToString();
    } else if (!details.tab_id || !details.frame_id) {
      return RespondNow(Error(
          "Either documentId or both tabId and frameId must be specified."));
    }
    frame_filter_ = details.frame_id;
    return RequestFrameTree(*details.tab_id);
  }

 private:
  ResponseAction RequestFrameTree(int tab_id) {
    if (!extension() || !extension()->permissions_data()->HasAPIPermission(
                            extensions::mojom::APIPermissionID::kWebNavigation)) {
      return RespondNow(Error("Missing webNavigation permission."));
    }
    frame_tab_ = tab_id;
    if (frame_tab_ < 0) {
      return RespondNow(WithArguments(base::Value()));
    }
    return Request();
  }

  ResponseAction Request() {
    const int64_t id = NextQuery();
    if (Queries().size() >= 32 ||
        !::org::chromorph::extension_runtime::ExtensionRuntimeServiceJni::
            requestHostTabs(base::android::AttachCurrentThread(), id, frame_tab_)) {
      return RespondNow(Error(kUnavailable));
    }
    // The Java callback always posts to this UI sequence, including failures.
    Queries().emplace(id, base::BindOnce(&HostSnapshotFunction::OnTabs, this));
    return RespondLater();
  }

  void OnTabs(const std::string& json) {
    auto reply = base::JSONReader::ReadDict(json, base::JSON_PARSE_RFC);
    const auto* rows = reply ? reply->FindList("tabs") : nullptr;
    auto* registry = browser_context()
                         ? extensions::ExtensionRegistry::Get(browser_context())
                         : nullptr;
    if (!rows || reply->FindInt("windowId").value_or(-1) < 0 ||
        !reply->FindBool("focused") || !registry || !extension() ||
        registry->enabled_extensions().GetByID(extension()->id()) != extension()) {
      Respond(Error(kUnavailable));
      return;
    }
    const auto* permissions = extension()->permissions_data();
    if (frame_tab_ >= 0 && rows->empty()) {
      Respond(WithArguments(base::Value()));
      return;
    }
    if (rows->empty() || (frame_tab_ >= 0 && rows->size() != 1)) {
      Respond(Error(kUnavailable));
      return;
    }
    base::ListValue result;
    for (const auto& item : *rows) {
      const auto* row = item.GetIfDict();
      if (!row || row->FindBool("incognito").value_or(true) ||
          !row->FindBool("active") || !row->FindBool("pinned") ||
          !row->FindInt("index") || !row->FindInt("id") ||
          row->FindInt("windowId") != reply->FindInt("windowId")) {
        Respond(Error(kUnavailable));
        return;
      }
      if (current_tab_ >= 0 && row->FindInt("id") != current_tab_) continue;
      if (requested_tab_ >= 0 && row->FindInt("id") != requested_tab_) continue;
      // The host admits exactly one unambiguous regular window.
      if (!query_.current_window.value_or(true) ||
          !query_.last_focused_window.value_or(true) ||
          (query_.window_id && *query_.window_id != windows::WINDOW_ID_CURRENT &&
           query_.window_id != row->FindInt("windowId")) ||
          (query_.index && *query_.index >= 0 && query_.index != row->FindInt("index")) ||
          (query_.active && query_.active != row->FindBool("active")) ||
          (query_.pinned && query_.pinned != row->FindBool("pinned"))) {
        continue;
      }
      const auto* spec = row->FindString("url");
      const auto* title = row->FindString("title");
      const GURL url = spec ? GURL(*spec) : GURL();
      // No activeTab grant can be inferred from a click, tab ID or URL.
      // The same access check gates both matching and the returned properties.
      const bool visible = url.is_valid() &&
          (permissions->HasAPIPermission(extensions::mojom::APIPermissionID::kTab) ||
           permissions->HasHostPermission(url) || extension()->origin().IsSameOriginWith(url));
      if (frame_tab_ >= 0) {
        if (!permissions->HasAPIPermission(extensions::mojom::APIPermissionID::kWebNavigation) ||
            !visible || !url.SchemeIsHTTPOrHTTPS() || url.has_username() ||
            url.has_password() || row->FindInt("id") != frame_tab_) {
          Respond(Error("Frame access unavailable for this tab."));
          return;
        }
        RespondWithFrame(*row, url);
        return;
      }
      if ((query_.title && !query_.title->empty() &&
           (!visible || !title ||
            !base::MatchPattern(base::UTF8ToUTF16(*title), base::UTF8ToUTF16(*query_.title)))) ||
          (!urls_.is_empty() && (!visible || !urls_.MatchesURL(url)))) {
        continue;
      }
      base::DictValue tab;
      for (const char* field : {"id", "windowId", "index", "pinned", "active", "incognito"}) {
        tab.Set(field, row->Find(field)->Clone());
      }
      if (visible) {
        tab.Set("url", url.spec());
        if (title) tab.Set("title", *title);
      }
      if (current_tab_ >= 0) {
        auto* contents = GetSenderWebContents();
        const auto* document = DocumentFor(contents);
        if (!document || document->owner.get() != extension() ||
            document->tab_id != current_tab_ ||
            !IsExtensionPage(*extension(), contents->GetLastCommittedURL())) {
          Respond(Error(kUnavailable));
          return;
        }
        tab.Set("url", contents->GetLastCommittedURL().spec());
        Respond(WithArguments(std::move(tab)));
        return;
      }
      result.Append(std::move(tab));
    }
    if (current_tab_ >= 0) {
      Respond(Error(kUnavailable));
      return;
    }
    if (requested_tab_ >= 0) {
      if (result.size() != 1) {
        Respond(Error(kUnavailable));
        return;
      }
      Respond(WithArguments(std::move(result[0])));
      return;
    }
    if (return_window_) {
      // Multi-window, picture-in-picture and custom tabs are rejected by
      // the host. Do not guess optional geometry or desktop state.
      // Even a filter with no matches requires a valid authenticated
      // snapshot. Missing capabilities must not look like an empty result.
      if (exclude_normal_ || (window_id_ != windows::WINDOW_ID_CURRENT &&
                              window_id_ != *reply->FindInt("windowId"))) {
        if (all_windows_) {
          Respond(WithArguments(base::ListValue()));
        } else {
          Respond(Error("No matching browser window."));
        }
        return;
      }
      base::DictValue window;
      window.Set("id", *reply->FindInt("windowId"));
      window.Set("focused", *reply->FindBool("focused"));
      window.Set("type", "normal");
      window.Set("incognito", false);
      window.Set("alwaysOnTop", false);
      if (populate_) {
        window.Set("tabs", std::move(result));
      }
      if (all_windows_) {
        base::ListValue list;
        list.Append(std::move(window));
        Respond(WithArguments(std::move(list)));
      } else {
        Respond(WithArguments(std::move(window)));
      }
    } else {
      Respond(WithArguments(std::move(result)));
    }
  }

  void RespondWithFrame(const base::DictValue& row, const GURL& url) {
    using FrameMap = extensions::ExtensionApiFrameIdMap;
    const auto* raw = row.FindString("documentId");
    const auto process = row.FindInt("processId");
    if (!raw || !process || *process <= 0) {
      Respond(Error(kUnavailable));
      return;
    }
    const auto document = FrameMap::DocumentIdFromString(*raw);
    if (document.is_empty()) {
      Respond(Error(kUnavailable));
      return;
    }
    // Chrome checks each RFH against the primary frame and attests the
    // renderer for each child. Require a complete, parent-first tree.
    const int count = row.FindInt("frameCount").value_or(-1);
    const auto* children = row.FindList("children");
    if (count < 1 || count > 32 ||
        (children ? children->size() : 0u) != static_cast<size_t>(count - 1)) {
      Respond(Error(kUnavailable));
      return;
    }
    std::vector<frames::Results::DetailsType> result;
    auto& frame = result.emplace_back();
    frame.url = url.spec();
    frame.frame_id = FrameMap::kTopFrameId;
    frame.parent_frame_id = FrameMap::kInvalidFrameId;
    frame.document_id = document.ToString();
    frame.frame_type = types::FrameType::kOutermostFrame;
    frame.document_lifecycle = types::DocumentLifecycle::kActive;
    frame.process_id = *process;
    frame.error_occurred = false;
    if (children) {
      std::map<int, std::string> parents{{frame.frame_id, frame.document_id}};
      std::set<std::string> seen{frame.document_id};
      const auto* permissions = extension()->permissions_data();
      for (const auto& child : *children) {
        const auto* node = child.GetIfDict();
        const auto* child_url = node ? node->FindString("url") : nullptr;
        const auto* token = node ? node->FindString("document") : nullptr;
        if (!child_url || !token) {
          Respond(Error(kUnavailable));
          return;
        }
        const auto id = node->FindInt("id").value_or(-1);
        const auto parent = node->FindInt("parent").value_or(-1);
        const auto child_process = node->FindInt("processId");
        const auto doc = FrameMap::DocumentIdFromString(*token);
        const GURL address(*child_url);
        const bool visible =
            address.IsAboutBlank() || address.IsAboutSrcdoc() ||
            (address.SchemeIsHTTPOrHTTPS() && !address.has_username() &&
             !address.has_password() &&
             (permissions->HasAPIPermission(extensions::mojom::APIPermissionID::kTab) ||
              permissions->HasHostPermission(address)));
        if (!child_process || *child_process <= 0 ||
            !address.is_valid() || !visible || doc.is_empty() ||
            id <= 0 || parents.contains(id) || !parents.contains(parent) ||
            !seen.insert(doc.ToString()).second) {
          Respond(Error(kUnavailable));
          return;
        }
        auto& sub = result.emplace_back();
        sub.url = address.spec();
        sub.frame_id = id;
        sub.parent_frame_id = parent;
        sub.document_id = doc.ToString();
        sub.parent_document_id = parents.at(parent);
        sub.frame_type = types::FrameType::kSubFrame;
        sub.document_lifecycle = types::DocumentLifecycle::kActive;
        sub.process_id = *child_process;
        sub.error_occurred = false;
        parents.emplace(id, sub.document_id);
      }
    }
    // Match only after validating every parent, document and URL in the
    // authenticated snapshot. An old document cannot select a new occupant
    // of the same frame. processId is deprecated and ignored by Chromium.
    if (frame_filter_ || document_filter_) {
      for (const auto& item : result) {
        if ((frame_filter_ && item.frame_id != *frame_filter_) ||
            (document_filter_ && item.document_id != *document_filter_)) {
          continue;
        }
        one_frame::Results::Details details;
        details.url = item.url;
        details.error_occurred = item.error_occurred;
        details.parent_frame_id = item.parent_frame_id;
        details.document_id = item.document_id;
        details.parent_document_id = item.parent_document_id;
        details.frame_type = item.frame_type;
        details.document_lifecycle = item.document_lifecycle;
        Respond(ArgumentList(one_frame::Results::Create(details)));
        return;
      }
      Respond(WithArguments(base::Value()));
      return;
    }
    Respond(ArgumentList(frames::Results::Create(result)));
  }

  tabs::Query::Params::QueryInfo query_;
  extensions::URLPatternSet urls_;
  int window_id_ = windows::WINDOW_ID_CURRENT;
  bool all_windows_ = false;
  bool exclude_normal_ = false;
  bool return_window_ = false;
  bool populate_ = false;
  int frame_tab_ = -1;
  std::optional<int> frame_filter_;
  std::optional<std::string> document_filter_;
  int requested_tab_ = -1;
  int current_tab_ = -1;
};

class GetCurrentTabFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("tabs.getCurrent", TABS_GETCURRENT)
  ResponseAction Run() override { return QueryCurrent(); }

 private:
  ~GetCurrentTabFunction() override = default;
};

class ChromorphTabsGetFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("tabs.get", TABS_GET)
  ResponseAction Run() override { return GetTab(); }

 private:
  ~ChromorphTabsGetFunction() override = default;
};

class ChromorphTabsQueryFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("tabs.query", TABS_QUERY)
  ResponseAction Run() override { return QueryTabs(); }

 private:
  ~ChromorphTabsQueryFunction() override = default;
};

class ChromorphWindowsGetFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("windows.get", WINDOWS_GET)
  ResponseAction Run() override { return QueryWindow<windows::Get::Params>(); }

 private:
  ~ChromorphWindowsGetFunction() override = default;
};

class ChromorphWindowsGetAllFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("windows.getAll", WINDOWS_GETALL)
  ResponseAction Run() override { return QueryWindow<windows::GetAll::Params>(); }

 private:
  ~ChromorphWindowsGetAllFunction() override = default;
};

// Adapted from chrome/browser/extensions/api/module/module.cc. Read the
// calling instance's native policy, independently of available host windows.
class AccessQueryFunction : public ExtensionFunction {
 protected:
  ~AccessQueryFunction() override = default;
  bool IsEnabledCaller() {
    auto* registry = browser_context()
                         ? extensions::ExtensionRegistry::Get(browser_context())
                         : nullptr;
    return registry && extension() &&
           registry->enabled_extensions().GetByID(extension_id()) == extension();
  }
};

class IncognitoAccessFunction final : public AccessQueryFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("extension.isAllowedIncognitoAccess",
                             EXTENSION_ISALLOWEDINCOGNITOACCESS)
  ResponseAction Run() override {
    if (!IsEnabledCaller()) return RespondNow(Error(kUnavailable));
    return RespondNow(WithArguments(
        extensions::util::IsIncognitoEnabled(extension_id(), browser_context())));
  }

 private:
  ~IncognitoAccessFunction() override = default;
};

class FileSchemeAccessFunction final : public AccessQueryFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("extension.isAllowedFileSchemeAccess",
                             EXTENSION_ISALLOWEDFILESCHEMEACCESS)
  ResponseAction Run() override {
    if (!IsEnabledCaller()) return RespondNow(Error(kUnavailable));
    return RespondNow(WithArguments(
        extensions::util::AllowFileAccess(extension_id(), browser_context())));
  }

 private:
  ~FileSchemeAccessFunction() override = default;
};

class ChromorphWindowsGetCurrentFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("windows.getCurrent", WINDOWS_GETCURRENT)
  ResponseAction Run() override {
    return QueryWindow<windows::GetCurrent::Params>();
  }

 private:
  ~ChromorphWindowsGetCurrentFunction() override = default;
};

class ChromorphWindowsGetLastFocusedFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("windows.getLastFocused", WINDOWS_GETLASTFOCUSED)
  ResponseAction Run() override {
    return QueryWindow<windows::GetLastFocused::Params>();
  }

 private:
  ~ChromorphWindowsGetLastFocusedFunction() override = default;
};

class ChromorphGetFrameFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("webNavigation.getFrame", WEBNAVIGATION_GETFRAME)
  ResponseAction Run() override { return QueryFrame(); }

 private:
  ~ChromorphGetFrameFunction() override = default;
};

class ChromorphGetAllFramesFunction final : public HostSnapshotFunction {
 public:
  DECLARE_EXTENSION_FUNCTION("webNavigation.getAllFrames", WEBNAVIGATION_GETALLFRAMES)
  ResponseAction Run() override { return QueryFrames(); }

 private:
  ~ChromorphGetAllFramesFunction() override = default;
};
}  // namespace

void OpenExtensionOptions(content::BrowserContext* context,
                          const extensions::Extension* extension,
                          base::OnceCallback<void(bool)> callback) {
  // ExtensionTabUtil opens options in a tab on Android, including options_ui
  // without open_in_tab. Android has no extensions guest view.
  GURL url;
  if (extension && extensions::OptionsPageInfo::HasOptionsPage(extension)) {
    url = extensions::OptionsPageInfo::GetOptionsPage(extension);
  }
  RequestDocument(context, extension, url, -1, -1, -1,
                  base::BindOnce([](base::OnceCallback<void(bool)> done,
                                    std::optional<base::DictValue> tab) {
                    std::move(done).Run(tab.has_value());
                  }, std::move(callback)));
}

void RegisterTabsQuery(ExtensionFunctionRegistry* registry) {
  registry->RegisterFunction<CreateDocumentFunction>();
  registry->RegisterFunction<GetCurrentTabFunction>();
  registry->RegisterFunction<ChromorphTabsQueryFunction>();
  registry->RegisterFunction<ChromorphTabsGetFunction>();
  registry->RegisterFunction<IncognitoAccessFunction>();
  registry->RegisterFunction<FileSchemeAccessFunction>();
  registry->RegisterFunction<ChromorphWindowsGetFunction>();
  registry->RegisterFunction<ChromorphWindowsGetAllFunction>();
  registry->RegisterFunction<ChromorphWindowsGetCurrentFunction>();
  registry->RegisterFunction<ChromorphWindowsGetLastFocusedFunction>();
  registry->RegisterFunction<ChromorphGetAllFramesFunction>();
  registry->RegisterFunction<ChromorphGetFrameFunction>();
}

void CompleteTabsQuery(int64_t request_id, const std::string& result) {
  auto pending = Queries().extract(request_id);
  if (!pending.empty()) std::move(pending.mapped()).Run(result);
}

void CancelTabsQueries() {
  Documents().clear();
  Pending pending;
  pending.swap(Queries());
  for (auto& [id, reply] : pending) std::move(reply).Run("");
}

std::unique_ptr<ExtensionDocument> TakeDocument(content::BrowserContext* context,
                                                const std::string& ticket) {
  auto entry = Documents().extract(ticket);
  if (entry.empty()) return nullptr;
  auto& owner = entry.mapped()->owner;
  if (extensions::ExtensionRegistry::Get(context)->enabled_extensions().GetByID(
          owner->id()) != owner.get()) return nullptr;
  return std::move(entry.mapped());
}

void BindDocument(content::WebContents* contents, const ExtensionDocument& document) {
  contents->SetUserData(kDocumentKey, std::make_unique<BoundDocument>(document));
  extensions::SetViewType(contents, extensions::mojom::ViewType::kTabContents);
}

void RestrictDocumentNavigation(content::NavigationThrottleRegistry& registry) {
  auto& handle = registry.GetNavigationHandle();
  if (handle.IsInPrimaryMainFrame() && DocumentFor(handle.GetWebContents()))
    registry.AddThrottle(std::make_unique<DocumentThrottle>(registry));
}
}  // namespace chromorph
