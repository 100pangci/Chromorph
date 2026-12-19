// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_content_world.h"

#include <algorithm>
#include <deque>
#include <map>
#include <optional>
#include <set>
#include <utility>
#include <variant>
#include <vector>

#include "base/base64.h"
#include "base/functional/bind.h"
#include "base/json/json_reader.h"
#include "base/json/json_writer.h"
#include "base/memory/raw_ptr.h"
#include "base/memory/weak_ptr.h"
#include "base/no_destructor.h"
#include "base/strings/string_util.h"
#include "base/task/sequenced_task_runner.h"
#include "base/time/time.h"
#include "base/unguessable_token.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/child_process_host.h"
#include "content/public/browser/render_process_host.h"
#include "engine/extension_apk/content_script_schedule.h"
#include "engine/extension_apk/network_renderer.h"
#include "engine/extension_apk/script_frame_tree.h"
#include "extensions/browser/api/declarative_net_request/request_action.h"
#include "extensions/browser/api/declarative_net_request/rules_monitor_service.h"
#include "extensions/browser/api/declarative_net_request/ruleset_manager.h"
#include "extensions/browser/api/declarative_net_request/utils.h"
#include "extensions/browser/api/messaging/channel_endpoint.h"
#include "extensions/browser/api/messaging/message_service.h"
#include "extensions/browser/api/scripting/scripting_api.h"
#include "extensions/browser/api/web_request/permission_helper.h"
#include "extensions/browser/api/web_request/web_request_info.h"
#include "extensions/browser/api/web_request/web_request_permissions.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/extension_user_script_loader.h"
#include "extensions/browser/load_and_localize_file.h"
#include "extensions/browser/user_script_manager.h"
#include "extensions/browser/user_script_world_configuration_manager.h"
#include "extensions/common/api/messaging/message.h"
#include "extensions/common/api/messaging/messaging_endpoint.h"
#include "extensions/common/api/web_request/web_request_resource_type.h"
#include "extensions/common/extension.h"
#include "extensions/common/extension_resource.h"
#include "extensions/common/manifest_handlers/content_scripts_handler.h"
#include "extensions/common/manifest_handlers/csp_info.h"
#include "extensions/common/mojom/api_permission_id.mojom-shared.h"
#include "extensions/common/permissions/permissions_data.h"
#include "extensions/common/user_script.h"
#include "services/network/public/cpp/content_security_policy/content_security_policy.h"
#include "services/network/public/mojom/content_security_policy.mojom.h"
#include "url/origin.h"

namespace chromorph {
namespace {

using extensions::Extension;
using extensions::ExtensionApiFrameIdMap;
using extensions::Message;
using extensions::MessagePort;
using extensions::MessageService;
using extensions::PortId;
using extensions::mojom::ChannelType;
using extensions::mojom::ExecutionWorld;
using extensions::mojom::RunLocation;
using Source = extensions::UserScript::Source;

constexpr size_t kScriptBudget = 1024 * 1024;
constexpr size_t kInlineScriptBytes = 80 * 1024;
constexpr size_t kScriptPartBytes = 60 * 1024;
constexpr size_t kMessageBudget = 48 * 1024;
constexpr auto kLease = base::Seconds(20);
constexpr auto kReplyTimeout = base::Seconds(10);

std::string Token() {
  return base::UnguessableToken::Create().ToString();
}

std::string String(const base::DictValue& d, const char* key) {
  const std::string* value = d.FindString(key);
  return value ? *value : std::string();
}

base::DictValue Failure(const char* why) {
  base::DictValue result;
  result.Set("ok", false);
  result.Set("detail", why);
  return result;
}

namespace dnr = extensions::declarative_net_request;

// One authenticated Chrome document can submit network observations even
// when no extension has a registered script on that site. The token is never
// sent to a renderer. Chrome retains ownership of the real paused request.
struct NetworkDocument {
  raw_ptr<content::BrowserContext> owner;
  std::string peer;
  std::string key;
  url::Origin origin;
  ExtensionApiFrameIdMap::FrameData frame;
  int process;
  content::ChildProcessId child;
  base::TimeTicks seen;
  int last_sequence = 0;
};

std::map<int, NetworkDocument>& NetworkDocuments() {
  static base::NoDestructor<std::map<int, NetworkDocument>> documents;
  return *documents;
}

void PrepareNetwork(content::BrowserContext* context, const std::string& peer,
                    int tab, int window, int process,
                    ExtensionApiFrameIdMap::DocumentId document,
                    const GURL& url, bool offered, base::DictValue& result) {
  auto& documents = NetworkDocuments();
  const auto now = base::TimeTicks::Now();
  std::erase_if(documents, [&](const auto& entry) {
    const auto& old = entry.second;
    return entry.first == tab || old.peer != peer || now - old.seen >= kLease;
  });
  if (!offered || process <= 0 || peer.empty() || context->IsOffTheRecord() ||
      !url.SchemeIs("https") ||
      url.has_username() || url.has_password() || documents.size() >= 32) {
    return;
  }
  const auto& enabled =
      extensions::ExtensionRegistry::Get(context)->enabled_extensions();
  for (const auto& extension : enabled) {
    if (!dnr::HasAnyDNRPermission(*extension)) {
      continue;
    }
    ExtensionApiFrameIdMap::FrameData frame;
    frame.frame_id = ExtensionApiFrameIdMap::kTopFrameId;
    frame.parent_frame_id = ExtensionApiFrameIdMap::kInvalidFrameId;
    frame.tab_id = tab;
    frame.window_id = window;
    frame.document_id = document;
    frame.frame_type = extensions::api::extension_types::FrameType::kOutermostFrame;
    frame.document_lifecycle = extensions::api::extension_types::DocumentLifecycle::kActive;
    auto key = Token();
    auto child = NetworkRenderer(documents, context, peer, process,
        &content::ChildProcessHost::GenerateChildProcessUniqueId);
    documents.emplace(tab, NetworkDocument{context, peer, key,
        url::Origin::Create(url), frame, process, child, now});
    result.Set("networkKey", std::move(key));
    return;
  }
}

base::DictValue NetworkRequest(content::BrowserContext* context,
                               const std::string& peer,
                               const base::DictValue& request) {
  auto& documents = NetworkDocuments();
  auto it = documents.find(request.FindInt("tabId").value_or(-1));
  if (it == documents.end() || it->second.peer != peer ||
      it->second.owner != context || it->second.key != String(request, "key") ||
      it->second.frame.document_id != ExtensionApiFrameIdMap::DocumentIdFromString(
          String(request, "documentId"))) {
    return Failure("no network document");
  }
  auto& document = it->second;
  const auto now = base::TimeTicks::Now();
  base::DictValue result;
  result.Set("ok", true);
  const auto action = String(request, "action");
  if (action == "release") {
    documents.erase(it);
    return result;
  }
  if (now - document.seen >= kLease || context->IsOffTheRecord()) {
    documents.erase(it);
    return Failure("expired network document");
  }
  document.seen = now;
  if (action == "renew") {
    return result;
  }
  const int sequence = request.FindInt("sequence").value_or(0);
  const GURL url(String(request, "url"));
  const auto type = String(request, "type");
  if (action != "evaluate" || sequence <= document.last_sequence ||
      (type != "Fetch" && type != "XHR") || String(request, "method") != "GET" ||
      !url.is_valid() || !url.SchemeIs("https") || url.has_username() ||
      url.has_password() || url.has_ref() ||
      document.origin.Serialize() != String(request, "origin") ||
      request.FindInt("processId") != document.process) {
    return Failure("unverified network request");
  }
  document.last_sequence = sequence;
  auto* service = dnr::RulesMonitorService::Get(context);
  auto* permissions = extensions::PermissionHelper::Get(context);
  if (!service || !service->ruleset_manager() || !permissions) {
    return Failure("network policy unavailable");
  }
  // Reserve an embedder child ID in this runtime's namespace. Never resolve
  // a Chrome process number against a local privileged renderer or supply a
  // local frame routing ID. The real Chrome process is checked above.
  auto child = document.child;
  if (child.is_null() || content::RenderProcessHost::FromID(child)) {
    return Failure("ambiguous renderer identity");
  }
  extensions::WebRequestInfoInitParams params;
  params.url = url;
  params.method = "GET";
  params.initiator = document.origin;
  params.frame_data = document.frame;
  params.global_id.child_id = child;
  // Both script APIs are WebRequestResourceType::XHR upstream. The Network
  // event doesn't expose XMLHttpRequest.open's async argument. Leave it
  // unset for XHR. Neither HideRequest nor DNR uses it. This projection
  // must not be dispatched to webRequest listeners.
  params.web_request_type = extensions::WebRequestResourceType::XHR;
  if (type == "Fetch") {
    params.is_async = true;
  }
  extensions::WebRequestInfo info(std::move(params));
  if (WebRequestPermissions::HideRequest(permissions, info)) {
    return Failure("hidden request");
  }
  const auto& actions = service->ruleset_manager()->EvaluateBeforeRequest(
      info, /*is_incognito_context=*/false);
  bool cancel = false;
  if (actions.size() == 1 && actions.front().IsBlockOrCollapse()) {
    const auto* winner = extensions::ExtensionRegistry::Get(context)
        ->enabled_extensions().GetByID(actions.front().extension_id);
    cancel = winner && dnr::HasAnyDNRPermission(*winner);
  }
  result.Set("cancel", cancel);
  result.Set("sequence", sequence);
  result.Set("documentId", document.frame.document_id.ToString());
  return result;
}

// The extension, file list and target origin are never supplied by page JS.
// Use the manifest handler's parsed scripts and Chromium's access decision.
bool Allowed(const Extension& extension, const GURL& url, Source source) {
  if (!url.SchemeIsHTTPOrHTTPS() || url.has_username() || url.has_password()) {
    return false;
  }
  // Like ExtensionInjectionHost, dynamic content scripts need explicit
  // page access. Neither the boolean Can* helpers (which accept kWithheld)
  // nor an unproven per-tab grant can authorize delivery.
  const auto* permissions = extension.permissions_data();
  using Access = extensions::PermissionsData::PageAccess;
  if (source == Source::kStaticContentScript) {
    return permissions->GetContentScriptAccess(url, -1, nullptr) == Access::kAllowed;
  }
  return (source == Source::kDynamicContentScript ||
          source == Source::kDynamicUserScript) &&
         permissions->GetPageAccess(url, -1, nullptr) == Access::kAllowed;
}

struct UserPolicy {
  std::string csp;
  bool messaging;
  bool operator==(const UserPolicy&) const = default;
};

// AreUserScriptsAllowed also covers optional permissions. Require an active
// API grant separately, both at planning and on every subsequent operation.
std::optional<UserPolicy> CurrentUserPolicy(content::BrowserContext* context,
                                            const Extension& extension) {
  auto* manager = extensions::ExtensionSystem::Get(context)->user_script_manager();
  if (!manager || !extension.permissions_data()->HasAPIPermission(
                      extensions::mojom::APIPermissionID::kUserScripts) ||
      !manager->AreUserScriptsAllowed(extension)) {
    return std::nullopt;
  }
  auto* config = extensions::UserScriptWorldConfigurationManager::Get(context);
  if (!config) {
    return std::nullopt;
  }
  auto info = config->GetUserScriptWorldInfo(extension.id(), std::nullopt);
  if (!info || info->world_id || info->extension_id != extension.id()) {
    return std::nullopt;
  }
  auto csp = info->csp ? info->csp : extensions::CSPInfo::GetIsolatedWorldCSP(extension);
  if (!csp || csp->empty() || csp->size() > 4096) {
    return std::nullopt;
  }
  return UserPolicy{std::move(*csp), info->enable_messaging};
}

// Blink's inspector worlds inherit the document security origin. Never let
// 'self' resolve to that origin. Only forward an unambiguous source-list
// policy, parsed by Chromium both before and after making 'self' explicit.
std::optional<std::string> HostPolicy(const Extension& extension,
                                      const std::string& csp) {
  auto valid = [&](const std::string& policy, bool translated) {
    auto parsed = network::ParseContentSecurityPolicies(
        policy, network::mojom::ContentSecurityPolicyType::kEnforce,
        network::mojom::ContentSecurityPolicySource::kHTTP, extension.url());
    if (parsed.size() != 1 || !parsed.front()->parsing_errors.empty() ||
        parsed.front()->directives.empty() ||
        parsed.front()->raw_directives.size() != parsed.front()->directives.size()) {
      return false;
    }
    for (const auto& [directive, list] : parsed.front()->directives) {
      if ((translated && list->allow_self) ||
          std::ranges::any_of(list->sources, [](const auto& source) {
            return source->scheme.empty();
          })) {
        return false;
      }
    }
    return true;
  };
  if (!std::ranges::all_of(csp, [](char c) { return c >= ' ' && c <= '~'; }) ||
      !valid(csp, false)) {
    return std::nullopt;
  }
  std::string value;
  for (size_t i = 0; i < csp.size();) {
    if (csp[i] == ' ' || csp[i] == ';') {
      value += csp[i++];
      continue;
    }
    auto end = std::min(csp.size(), csp.find_first_of(" ;", i));
    auto token = std::string_view(csp).substr(i, end - i);
    if (base::EqualsCaseInsensitiveASCII(token, "'self'")) {
      value += extension.origin().Serialize();
    } else {
      value += token;
    }
    i = end;
  }
  if (value.size() > 4096 || !valid(value, true)) {
    return std::nullopt;
  }
  return value;
}

struct File {
  int stage;
  Source source;
  std::string script_id;
  base::FilePath path;
  std::optional<std::string> code;
  bool operator==(const File&) const = default;
};

std::vector<File> SelectFiles(content::BrowserContext* context,
                              const Extension& extension, const GURL& url,
                              ExecutionWorld target, bool staged, bool child) {
  std::vector<File> files;
  std::set<std::pair<int, std::string>> seen;
  auto collect = [&](const extensions::UserScriptList& scripts, Source source) {
    for (const auto& script : scripts) {
      if (script->GetSource() != source || script->execution_world() != target ||
          script->world_id() ||
          !script->MatchesDocument(url, child)) {
        continue;
      }
      int stage;
      switch (script->run_location()) {
        case RunLocation::kDocumentStart:
          stage = ContentScriptSchedule::kStart;
          break;
        case RunLocation::kDocumentEnd:
          stage = ContentScriptSchedule::kEnd;
          break;
        case RunLocation::kDocumentIdle:
          stage = ContentScriptSchedule::kIdle;
          break;
        default:
          continue;
      }
      if (!staged && stage != ContentScriptSchedule::kStart) {
        continue;
      }
      for (const auto& js : script->js_scripts()) {
        if (target == ExecutionWorld::kUserScript &&
            js->source() == extensions::UserScript::Content::Source::kInlineCode) {
          files.push_back({stage, source, script->id(), {},
                           std::string(js->GetContent())});
        } else if (js->source() == extensions::UserScript::Content::Source::kFile &&
                   !js->relative_path().empty() &&
                   (target == ExecutionWorld::kUserScript ||
                    seen.emplace(stage, js->url().GetPath()).second)) {
          files.push_back({stage, source, script->id(), js->relative_path(),
                           std::nullopt});
        }
        if (files.size() > 32) {
          return;
        }
      }
    }
  };
  const bool user = target == ExecutionWorld::kUserScript;
  if (!user && Allowed(extension, url, Source::kStaticContentScript)) {
    collect(extensions::ContentScriptsInfo::GetContentScripts(&extension),
            Source::kStaticContentScript);
  }
  const auto dynamic_source = user ? Source::kDynamicUserScript
                                   : Source::kDynamicContentScript;
  if (staged && Allowed(extension, url, dynamic_source) &&
      (!user || CurrentUserPolicy(context, extension))) {
    auto* manager = extensions::ExtensionSystem::Get(context)->user_script_manager();
    if (manager) {
      auto* loader = manager->GetUserScriptLoaderForExtension(extension.id());
      // The separate userScripts permission and user toggle are never
      // inferred from a scripting registration.
      collect(loader->GetLoadedDynamicScripts(), dynamic_source);
    }
  }
  std::stable_sort(files.begin(), files.end(),
                   [](const File& a, const File& b) { return a.stage < b.stage; });
  return files;
}

struct FrameScope {
  raw_ptr<content::BrowserContext> owner;
  std::string peer;
  std::string key;
  base::DictValue tab;
  ScriptFrameTree tree;
  base::TimeTicks seen;
  bool programmatic;
};

std::map<int, FrameScope>& Scopes() {
  static base::NoDestructor<std::map<int, FrameScope>> scopes;
  return *scopes;
}

bool HasChildScripts(content::BrowserContext* context) {
  auto eligible = [](const auto& script) {
    return script->match_all_frames() && !script->js_scripts().empty() &&
           !script->world_id();
  };
  auto* manager = extensions::ExtensionSystem::Get(context)->user_script_manager();
  for (const auto& extension :
       extensions::ExtensionRegistry::Get(context)->enabled_extensions()) {
    if (std::ranges::any_of(
            extensions::ContentScriptsInfo::GetContentScripts(extension.get()), eligible)) {
      return true;
    }
    if (manager) {
      auto* loader = manager->GetUserScriptLoaderForExtension(extension->id());
      if (loader && std::ranges::any_of(loader->GetLoadedDynamicScripts(), eligible)) {
        return true;
      }
    }
  }
  return false;
}

bool CurrentChild(content::BrowserContext* context, const std::string& peer,
                  const ExtensionApiFrameIdMap::FrameData& frame) {
  if (frame.frame_id == ExtensionApiFrameIdMap::kTopFrameId) {
    return true;
  }
  auto it = Scopes().find(frame.tab_id);
  if (it == Scopes().end() || it->second.owner != context || it->second.peer != peer ||
      base::TimeTicks::Now() - it->second.seen >= kLease) {
    return false;
  }
  const auto& nodes = it->second.tree.nodes();
  auto node = nodes.find(frame.frame_id);
  return node != nodes.end() && node->second.document == frame.document_id.ToString() &&
         node->second.parent == frame.parent_frame_id &&
         node->second.parent_document == frame.parent_document_id.ToString();
}

struct Channel {
  PortId port;
  bool inbound;
  bool persistent;
  base::TimeTicks deadline;
};

bool CanInject(const Extension& extension, const GURL& url) {
  return extension.permissions_data()->HasAPIPermission(
             extensions::mojom::APIPermissionID::kScripting) &&
         Allowed(extension, url, Source::kDynamicContentScript);
}

struct Injection {
  std::string nonce;
  int stage;
  bool isolated;
  base::TimeTicks deadline;
  base::DictValue payload;
  extensions::ScriptExecutor::ScriptFinishedCallback callback;
  bool sent = false;
};

// Only accessed on the native UI sequence. Keys never leave the authenticated
// host peer. A port holds a WeakPtr, not a reference to a previous profile.
struct World {
  raw_ptr<content::BrowserContext> owner = nullptr;
  scoped_refptr<const Extension> extension;
  std::string peer;
  GURL url;
  MessageService::RemoteFrame source;
  ExecutionWorld target = ExecutionWorld::kIsolated;
  std::optional<UserPolicy> user_policy;
  bool staged = false;
  bool tab_ports = false;
  bool programmatic = false;
  bool confirmed = false;
  bool injected = false;
  bool restored = false;
  bool saved = false;
  std::deque<Injection> injections;
  std::vector<File> files;
  ContentScriptSchedule schedule;
  bool loaded = false;
  bool bound = false;
  bool failed = false;
  base::TimeTicks seen = base::TimeTicks::Now();
  base::ListValue scripts;
  std::string script_stream;
  size_t script_offset = 0;
  base::ListValue events;
  std::map<std::string, Channel> channels;
  base::WeakPtrFactory<World> weak{this};

  bool CanMessage() const {
    return target == ExecutionWorld::kIsolated ||
           (target == ExecutionWorld::kUserScript && user_policy &&
            user_policy->messaging);
  }

  bool Live(content::BrowserContext* context) const {
    return owner == context && !failed && base::TimeTicks::Now() - seen < kLease &&
           CurrentChild(context, peer, source.frame) &&
           extensions::ExtensionRegistry::Get(context)
                   ->enabled_extensions().GetByID(extension->id()) == extension.get() &&
           HasAccess(url) &&
           (target != ExecutionWorld::kUserScript ||
            (user_policy && CurrentUserPolicy(context, *extension) == user_policy));
  }

  bool HasAccess(const GURL& candidate) const {
    if (files.empty()) {
      return programmatic && CanInject(*extension, candidate);
    }
    return std::ranges::all_of(files, [&](const File& file) {
      return Allowed(*extension, candidate, file.source);
    });
  }

  void Queue(const std::string& op, const std::string& id, std::string data,
             const base::DictValue* sender = nullptr) {
    if (events.size() >= 32 || data.size() > kMessageBudget) {
      failed = true;
      return;
    }
    base::DictValue event;
    event.Set("op", op);
    event.Set("id", id);
    event.Set("data", std::move(data));
    if (sender) {
      event.Set("sender", sender->Clone());
    }
    events.Append(std::move(event));
  }
};

using Store = std::map<std::string, std::unique_ptr<World>>;
Store& Worlds() {
  static base::NoDestructor<Store> worlds;
  return *worlds;
}

class HostPort final : public MessagePort {
 public:
  HostPort(MessageService* service, const PortId& port, World& world,
           const std::string& key)
      : MessagePort(service->GetChannelDelegate(), port),
        world_(world.weak.GetWeakPtr()), key_(key) {}

  bool IsValidPort() override {
    return world_ && !world_->failed && world_->channels.contains(key_);
  }

  // OpenChannelToTabImpl derives these values from the actual initiating
  // extension frame or worker. Never take a sender from the content wire.
  void DispatchOnConnect(
      ChannelType type, const std::string& name,
      std::optional<base::DictValue> source_tab,
      const ExtensionApiFrameIdMap::FrameData&,
      int, int, const extensions::MessagingEndpoint& endpoint,
      const std::string& target, const GURL& source_url,
      std::optional<url::Origin> origin,
      const std::set<base::UnguessableToken>&) override {
    if (!IsValidPort() || !world_->tab_ports) {
      return;
    }
    const auto& channel = world_->channels.at(key_);
    if (!channel.inbound || source_tab || sender_ || name.size() > 512 ||
        type != (channel.persistent ? ChannelType::kConnect : ChannelType::kSendMessage) ||
        endpoint.type != extensions::MessagingEndpoint::Type::kExtension ||
        endpoint.extension_id != target || target != world_->extension->id() ||
        !origin || *origin != world_->extension->origin() ||
        !source_url.is_valid() || !origin->IsSameOriginWith(source_url)) {
      world_->failed = true;
      return;
    }
    sender_.emplace();
    sender_->Set("id", target);
    sender_->Set("url", source_url.spec());
    sender_->Set("origin", origin->Serialize());
    if (channel.persistent) {
      world_->Queue("incoming", key_, name, &*sender_);
    }
  }

  void DispatchOnMessage(Message message) override {
    if (!IsValidPort()) {
      return;
    }
    if (!std::holds_alternative<std::string>(message.message_data())) {
      world_->failed = true;
      return;
    }
    const auto& channel = world_->channels.at(key_);
    if (channel.inbound && world_->tab_ports && !sender_) {
      world_->failed = true;
      return;
    }
    world_->Queue(channel.persistent ? "message" :
                  (channel.inbound ? "request" : "answer"),
                  key_, message.data(), sender_ && !channel.persistent ? &*sender_ : nullptr);
  }

  void DispatchOnDisconnect(const std::string& error) override {
    if (!IsValidPort()) {
      return;
    }
    world_->channels.erase(key_);
    world_->Queue("disconnect", key_, error);
  }

 private:
  const base::WeakPtr<World> world_;
  const std::string key_;
  std::optional<base::DictValue> sender_;
};

void FinishInjection(World& world, std::string error,
                     base::Value value = base::Value()) {
  auto task = std::move(world.injections.front());
  world.injections.pop_front();
  std::vector<extensions::ScriptExecutor::FrameResult> frames(1);
  auto& frame = frames.front();
  frame.frame_id = world.source.frame.frame_id;
  frame.document_id = world.source.frame.document_id;
  frame.url = world.url;
  frame.frame_responded = task.sent;
  frame.error = std::move(error);
  frame.value = std::move(value);
  // ExtensionFunction may synchronously tear down the profile on reply.
  base::SequencedTaskRunner::GetCurrentDefault()->PostTask(
      FROM_HERE, base::BindOnce(std::move(task.callback), std::move(frames)));
}

void Drop(content::BrowserContext* context, const std::string& key) {
  auto entry = Worlds().extract(key);
  if (entry.empty()) {
    return;
  }
  World& world = *entry.mapped();
  world.weak.InvalidateWeakPtrs();
  while (!world.injections.empty()) {
    FinishInjection(world, "The target document is no longer available.");
  }
  auto* service = MessageService::Get(context);
  for (const auto& [id, channel] : world.channels) {
    service->CloseChannel(channel.port, "The content document was unloaded.");
  }
}

void Expire(std::string key, base::WeakPtr<World> world) {
  if (!world) {
    return;
  }
  auto* context = world->owner.get();
  if (!world->Live(context)) {
    Drop(context, key);
    return;
  }
  while (!world->injections.empty() &&
         world->injections.front().deadline <= base::TimeTicks::Now()) {
    FinishInjection(*world, "The frame did not respond in time.");
  }
  for (auto it = world->channels.begin(); it != world->channels.end();) {
    if (!it->second.persistent && it->second.deadline <= base::TimeTicks::Now()) {
      auto entry = world->channels.extract(it++);
      world->Queue("disconnect", entry.key(), "Message port timed out.");
      MessageService::Get(context)->CloseChannel(entry.mapped().port,
                                                 "Message port timed out.");
    } else {
      ++it;
    }
  }
  base::SequencedTaskRunner::GetCurrentDefault()->PostDelayedTask(
      FROM_HERE, base::BindOnce(&Expire, std::move(key), world),
      base::Seconds(2));
}

void DidLoad(base::WeakPtr<World> world, std::vector<std::string> contents,
             std::optional<std::string> error) {
  if (!world) {
    return;
  }
  if (error || world->files.empty() || world->files.size() > 32 ||
      std::ranges::count_if(world->files, [](const File& f) {
        return !f.code.has_value();
      }) != static_cast<ptrdiff_t>(contents.size())) {
    world->failed = true;
    return;
  }
  size_t bytes = 0;
  auto next = contents.begin();
  for (const auto& file : world->files) {
    std::string script = file.code ? *file.code : std::move(*next++);
    bytes += script.size();
    if (bytes > kScriptBudget) {
      world->failed = true;
      return;
    }
    world->scripts.Append(std::move(script));
  }
  // Keep the original inline reply for small scripts. For larger resources
  // freeze the complete, ordered JSON array before the first host read.
  auto json = base::WriteJson(world->scripts);
  if (!json || json->size() > 2 * kScriptBudget) {
    world->failed = true;
    return;
  }
  if (json->size() > kInlineScriptBytes) {
    world->script_stream = std::move(*json);
    world->scripts = base::ListValue();
  }
  world->loaded = true;
}

// A frozen Page retains its isolated context, never a MessagePort or a
// pending callback. A ticket can be redeemed once by the same authenticated
// session and extension, for the same document and registration set.
struct SavedWorld {
  std::string ticket;
  std::string peer;
  scoped_refptr<const Extension> extension;
  int tab;
  ExtensionApiFrameIdMap::DocumentId document;
  url::Origin origin;
  std::vector<File> files;
};

std::deque<SavedWorld>& SavedWorlds() {
  static base::NoDestructor<std::deque<SavedWorld>> saved;
  return *saved;
}

base::DictValue Prepare(content::BrowserContext* context,
                        const std::string& peer, const base::DictValue& tab,
                        bool staged, bool tab_ports, bool user_worlds,
                        bool network, bool frame_scripts, bool programmatic,
                        int frame_id = 0,
                        const ScriptFrameTree::Node* child = nullptr,
                        const base::DictValue* resume = nullptr) {
  const auto doc = ExtensionApiFrameIdMap::DocumentIdFromString(
      child ? child->document : String(tab, "documentId"));
  const int tab_id = tab.FindInt("id").value_or(-1);
  const int window = tab.FindInt("windowId").value_or(-1);
  const GURL url(child ? child->url : String(tab, "url"));
  if (context->IsOffTheRecord() || !url.is_valid() || !url.SchemeIsHTTPOrHTTPS() ||
      doc.is_empty() ||
      tab_id < 0 || window < 0 || tab.FindBool("incognito").value_or(true) ||
      !tab.FindBool("active").value_or(false) ||
      tab.FindInt("processId").value_or(-1) <= 0) {
    return Failure("Unverified host document");
  }
  if (!child) {
    std::erase_if(SavedWorlds(), [&](const SavedWorld& item) {
      return item.peer != peer;
    });
    std::erase_if(Scopes(), [&](const auto& it) {
      return it.first == tab_id || it.second.peer != peer ||
             base::TimeTicks::Now() - it.second.seen >= kLease;
    });
    std::vector<std::string> expired;
    for (const auto& [key, world] : Worlds()) {
      if (world->source.frame.tab_id == tab_id || world->peer != peer) {
        expired.push_back(key);
      }
    }
    for (const auto& key : expired) {
      Drop(context, key);
    }
  }
  base::ListValue plans;
  for (const auto& extension :
       extensions::ExtensionRegistry::Get(context)->enabled_extensions()) {
    for (auto target : {ExecutionWorld::kMain, ExecutionWorld::kIsolated,
                        ExecutionWorld::kUserScript}) {
      const bool user = target == ExecutionWorld::kUserScript;
      if ((!staged && target != ExecutionWorld::kIsolated) ||
          (user && !user_worlds) || Worlds().size() >= 32) {
        continue;
      }
      auto selected = SelectFiles(context, *extension, url, target, staged, child != nullptr);
      const bool executor = staged && tab_ports && programmatic &&
          target == ExecutionWorld::kIsolated && CanInject(*extension, url);
      if ((selected.empty() && !executor) || selected.size() > 32) {
        continue;
      }
      if (resume) {
        if (!staged || !tab_ports || target != ExecutionWorld::kIsolated) {
          continue;
        }
        const auto* ticket = resume->FindString(extension->id());
        auto& saved = SavedWorlds();
        auto found = std::ranges::find_if(saved, [&](const SavedWorld& item) {
          return ticket && item.ticket == *ticket && item.peer == peer &&
                 item.extension.get() == extension.get() && item.tab == tab_id &&
                 item.document == doc && item.origin.IsSameOriginWith(url) &&
                 item.files == selected;
        });
        if (found == saved.end()) {
          continue;
        }
        saved.erase(found);
      }
      std::optional<UserPolicy> policy;
      std::optional<std::string> host_csp;
      if (user) {
        policy = CurrentUserPolicy(context, *extension);
        if (!policy || !(host_csp = HostPolicy(*extension, policy->csp))) {
          continue;
        }
      }
      std::vector<extensions::ExtensionResource> files;
      ContentScriptSchedule schedule;
      for (const auto& file : selected) {
        if (!schedule.Append(file.stage)) {
          return Failure("invalid native script order");
        }
        if (!file.code) {
          files.push_back(extension->GetResource(file.path));
        }
      }
      auto key = Token();
      auto& world = Worlds()[key] = std::make_unique<World>();
      world->owner = context;
      world->extension = extension;
      world->peer = peer;
      world->url = url;
      world->staged = staged;
      world->programmatic = executor;
      world->restored = resume != nullptr;
      world->target = target;
      world->user_policy = std::move(policy);
      world->tab_ports = staged && tab_ports && world->CanMessage();
      world->files = std::move(selected);
      world->schedule = std::move(schedule);
      auto& frame = world->source.frame;
      frame.frame_id = frame_id;
      frame.parent_frame_id = child ? child->parent : ExtensionApiFrameIdMap::kInvalidFrameId;
      if (child) {
        frame.parent_document_id =
            ExtensionApiFrameIdMap::DocumentIdFromString(child->parent_document);
      }
      frame.tab_id = tab_id;
      frame.window_id = window;
      frame.document_id = doc;
      frame.frame_type = child ? extensions::api::extension_types::FrameType::kSubFrame
                               : extensions::api::extension_types::FrameType::kOutermostFrame;
      frame.document_lifecycle = extensions::api::extension_types::DocumentLifecycle::kActive;
      for (const char* field : {"id", "index", "windowId", "active", "pinned", "incognito"}) {
        if (const auto* value = tab.Find(field)) {
          world->source.tab.Set(field, value->Clone());
        }
      }
      if (!child) {
        world->source.tab.Set("url", url.spec());
      }
      if (world->restored || world->files.empty()) {
        world->loaded = true;
      } else if (files.empty()) {
        DidLoad(world->weak.GetWeakPtr(), {}, std::nullopt);
      } else {
        extensions::LoadAndLocalizeResources(
            *extension, std::move(files), false, kScriptBudget,
            base::BindOnce(&DidLoad, world->weak.GetWeakPtr()));
      }
      Expire(key, world->weak.GetWeakPtr());
      base::DictValue item;
      item.Set("key", key);
      item.Set("id", extension->id());
      item.Set("root", extension->url().spec());
      if (executor) {
        item.Set("programmatic", true);
      }
      if (staged) {
        if (user) {
          item.Set("world", "USER_SCRIPT");
          item.Set("csp", std::move(*host_csp));
          item.Set("messaging", world->user_policy->messaging);
        } else {
          item.Set("world", target == ExecutionWorld::kMain ? "MAIN" : "ISOLATED");
        }
        if (world->tab_ports) {
          item.Set("tabPorts", true);
        }
        base::ListValue stages;
        if (world->restored) {
          item.Set("restored", true);
        } else {
          for (int stage : world->schedule.stages()) {
            stages.Append(stage);
          }
        }
        item.Set("stages", std::move(stages));
      }
      plans.Append(std::move(item));
    }
  }
  base::DictValue response;
  response.Set("ok", true);
  if (!child) {
    const int process = *tab.FindInt("processId");
    PrepareNetwork(context, peer, tab_id, window, process, doc, url, staged && network, response);
    if (!resume && frame_scripts && staged && tab_ports && user_worlds && Scopes().size() < 32 &&
        !url.has_username() && !url.has_password() && HasChildScripts(context)) {
      auto scope = Token();
      Scopes().emplace(tab_id, FrameScope{context, peer, scope, tab.Clone(),
          ScriptFrameTree(process, doc.ToString()), base::TimeTicks::Now(), programmatic});
      response.Set("frameScope", std::move(scope));
    }
  }
  if (staged) {
    response.Set("securityOrigin", url::Origin::Create(url).Serialize());
  }
  response.Set("plans", std::move(plans));
  return response;
}

// The signed host sends a complete logical tree. Never mix partial reads,
// or let a child preparation retire the primary or an unchanged sibling.
base::DictValue UpdateFrames(content::BrowserContext* context,
                             const std::string& peer, const base::DictValue& request) {
  const int tab = request.FindInt("tabId").value_or(-1);
  auto it = Scopes().find(tab);
  if (it == Scopes().end() || it->second.owner != context || it->second.peer != peer ||
      it->second.key != String(request, "scope") ||
      String(it->second.tab, "documentId") != String(request, "documentId") ||
      base::TimeTicks::Now() - it->second.seen >= kLease) {
    return Failure("stale frame scope");
  }
  auto& scope = it->second;
  const auto& root = scope.tree.nodes().at(0);
  base::DictValue response;
  response.Set("ok", true);
  const auto action = String(request, "action");
  if (action == "renew") {
    scope.seen = base::TimeTicks::Now();
    return response;
  }
  ScriptFrameTree next(root.process, root.document);
  if (action == "replace") {
    const auto* children = request.FindList("children");
    if (!children || children->size() > 31) {
      return Failure("missing frame tree");
    }
    for (const auto& item : *children) {
      const auto* row = item.GetIfDict();
      if (!row) {
        return Failure("invalid frame");
      }
      auto doc = ExtensionApiFrameIdMap::DocumentIdFromString(String(*row, "document"));
      if (doc.is_empty() ||
          !next.Add(row->FindInt("id").value_or(-1), row->FindInt("parent").value_or(-1),
                    row->FindInt("processId").value_or(-1), doc.ToString(),
                    String(*row, "url"), String(*row, "origin"))) {
        return Failure("inconsistent frame tree");
      }
    }
  } else if (action != "release") {
    return Failure("invalid frame action");
  }

  auto old = std::move(scope.tree);
  scope.tree = std::move(next);
  scope.seen = base::TimeTicks::Now();
  std::vector<std::string> stale;
  for (const auto& [key, world] : Worlds()) {
    const auto& frame = world->source.frame;
    if (frame.tab_id == tab && frame.frame_id > 0 &&
        (!old.nodes().contains(frame.frame_id) ||
         !scope.tree.Retains(frame.frame_id, old.nodes().at(frame.frame_id)))) {
      stale.push_back(key);
    }
  }
  for (const auto& key : stale) {
    Drop(context, key);
  }
  if (action == "release") {
    Scopes().erase(it);
    return response;
  }

  base::ListValue additions;
  for (const auto& [id, node] : scope.tree.nodes()) {
    if (id == 0 || old.Retains(id, node)) {
      continue;
    }
    const GURL child_url(node.url);
    if (!child_url.is_valid() || !child_url.SchemeIsHTTPOrHTTPS() ||
        child_url.has_username() || child_url.has_password() ||
        node.origin != url::Origin::Create(child_url).Serialize()) {
      continue;
    }
    auto result = Prepare(context, peer, scope.tab, true, true, true, false,
                          false, scope.programmatic, id, &node);
    const auto* plans = result.FindList("plans");
    if (plans && !plans->empty()) {
      result.Set("id", id);
      result.Set("document", node.document);
      additions.Append(std::move(result));
    }
  }
  response.Set("additions", std::move(additions));
  return response;
}

bool Handle(content::BrowserContext* context, World& world, const base::DictValue& event) {
  auto* service = MessageService::Get(context);
  auto op = String(event, "op");
  auto id = String(event, "id");
  auto data = String(event, "data");
  if (id.empty() || id.size() > 80 || data.size() > kMessageBudget) {
    return false;
  }
  const bool connect = op == "connect";
  if (op == "send" || connect) {
    if (id.front() != 's' || world.channels.size() >= 32 ||
        world.channels.contains(id) || (connect && data.size() > 512)) {
      return false;
    }
    PortId port(base::UnguessableToken::Create(), 1, true,
                extensions::mojom::SerializationFormat::kJson);
    world.channels.emplace(id, Channel{port, false, connect,
                                      base::TimeTicks::Now() + kReplyTimeout});
    const auto& ext = world.extension->id();
    if (world.source.frame.frame_id > 0) {
      const auto& scope = Scopes().at(world.source.frame.tab_id);
      const GURL top(String(scope.tab, "url"));
      const auto* permissions = world.extension->permissions_data();
      world.source.tab.Remove("url");
      if (permissions->HasAPIPermission(extensions::mojom::APIPermissionID::kTab) ||
          permissions->HasHostPermission(top)) {
        world.source.tab.Set("url", top.spec());
      }
    }
    service->OpenChannelToExtension(
        extensions::ChannelEndpoint(context), port,
        world.target == ExecutionWorld::kUserScript
            ? extensions::MessagingEndpoint::ForUserScript(ext)
            : extensions::MessagingEndpoint::ForContentScript(ext),
        std::make_unique<HostPort>(service, port, world, id), ext, world.url,
        connect ? ChannelType::kConnect : ChannelType::kSendMessage,
        connect ? data : std::string(), &world.source);
    if (!connect && world.channels.contains(id)) {
      service->PostMessage(port, Message(std::move(data), false));
    }
    return true;
  }
  auto it = world.channels.find(id);
  if (it == world.channels.end()) {
    return true;  // The other end already closed or timed out.
  }
  const auto channel = it->second;
  const bool unhandled = op == "unhandled" && channel.inbound && world.tab_ports;
  if (op == "close" || unhandled ||
      (op == "reply" && channel.inbound && !channel.persistent)) {
    world.channels.erase(it);
    if (op == "reply") {
      service->PostMessage(channel.port, Message(std::move(data), false));
    }
    service->CloseChannel(channel.port, unhandled
        ? "Could not establish connection. Receiving end does not exist." : "");
    return true;
  }
  if (op == "post" && channel.persistent) {
    service->PostMessage(channel.port, Message(std::move(data), false));
    return true;
  }
  return false;
}
// The browser process has no local WebContents for these tabs. Accept only
// an existing authenticated, regular, live document. In particular, never
// reinterpret an empty target list, ambiguous frame, or withheld site grant
// as permission to inject into the top frame.
bool ExecuteInHost(content::BrowserContext* context, const Extension& extension,
                   const extensions::scripting::InjectionTarget& target,
                   extensions::mojom::CodeInjectionPtr code, RunLocation when,
                   extensions::ScriptExecutor::ScriptFinishedCallback callback,
                   std::string* error) {
  auto reject = [&](const char* why) {
    *error = why;
    return false;
  };
  if (!context || context->IsOffTheRecord() || !code || target.tab_id < 0 ||
      target.all_frames.value_or(false) ||
      (target.document_ids && target.frame_ids) ||
      (target.document_ids && target.document_ids->size() != 1) ||
      (target.frame_ids && (target.frame_ids->size() != 1 ||
                            target.frame_ids->front() < 0))) {
    return reject("A single regular host frame or document is required.");
  }
  const int frame = target.document_ids ? -1 :
      (target.frame_ids ? target.frame_ids->front() : 0);
  std::string document;
  if (target.document_ids) {
    const auto id = ExtensionApiFrameIdMap::DocumentIdFromString(
        target.document_ids->front());
    if (id.is_empty()) {
      return reject("Invalid document ID.");
    }
    document = id.ToString();
  }

  World* match = nullptr;
  for (const auto& [key, world] : Worlds()) {
    const auto& source = world->source.frame;
    if (!world->programmatic || !world->confirmed ||
        world->extension.get() != &extension || source.tab_id != target.tab_id ||
        !ScriptFrameTree::Matches(source.frame_id, source.document_id.ToString(),
                                  frame, document) ||
        !world->Live(context) || !CanInject(extension, world->url)) {
      continue;
    }
    if (match) {
      return reject("Ambiguous host document.");
    }
    match = world.get();
  }
  if (!match) {
    return reject("No accessible, confirmed host document for this target.");
  }
  if (match->injections.size() >= 8) {
    return reject("Too many pending injections.");
  }

  base::DictValue payload;
  base::ListValue sources;
  bool isolated = false;
  if (code->is_js()) {
    const auto& js = *code->get_js();
    if (js.world_id || (js.world != ExecutionWorld::kMain &&
                        js.world != ExecutionWorld::kIsolated) ||
        js.user_gesture != blink::mojom::UserActivationOption::kDoNotActivate) {
      return reject("Unsupported execution world or user activation.");
    }
    isolated = js.world == ExecutionWorld::kIsolated;
    payload.Set("kind", isolated ? "isolated" : "main");
    for (auto& file : js.sources) {
      sources.Append(std::move(file->code));
    }
  } else {
    const auto& css = *code->get_css();
    if (css.css_origin != extensions::mojom::CSSOrigin::kAuthor) {
      return reject("Only author style sheets are supported in this host.");
    }
    const bool add = css.operation ==
        extensions::mojom::CSSInjection::Operation::kAdd;
    payload.Set("kind", add ? "insert" : "remove");
    for (auto& file : css.sources) {
      if (!file->key || file->key->empty()) {
        return reject("Missing CSS injection key.");
      }
      base::DictValue item;
      item.Set("key", *file->key);
      if (add) {
        item.Set("text", std::move(file->code));
      }
      sources.Append(std::move(item));
    }
  }
  if (sources.empty() || sources.size() > 32) {
    return reject("Invalid injection source count.");
  }
  auto nonce = Token();
  payload.Set("id", nonce);
  payload.Set("documentId", match->source.frame.document_id.ToString());
  payload.Set("sources", std::move(sources));
  const auto encoded = base::WriteJson(payload);
  if (!encoded || encoded->size() > kMessageBudget) {
    return reject("Injection exceeds the host transport budget.");
  }
  const int stage = when == RunLocation::kDocumentStart
                        ? ContentScriptSchedule::kStart
                        : ContentScriptSchedule::kIdle;
  match->injections.push_back({std::move(nonce), stage, isolated,
                               base::TimeTicks::Now() + kReplyTimeout,
                               std::move(payload), std::move(callback)});
  return true;
}

bool ExchangeInjections(World& world, const base::DictValue& request,
                        base::DictValue& result, bool completion) {
  const int ready = request.FindInt("ready").value_or(-2);
  if (!world.programmatic ||
      ExtensionApiFrameIdMap::DocumentIdFromString(String(request, "documentId")) !=
          world.source.frame.document_id ||
      (!completion && (ready < -1 || ready > ContentScriptSchedule::kIdle))) {
    return false;
  }
  if (!CanInject(*world.extension, world.url)) {
    world.confirmed = false;
    while (!world.injections.empty()) {
      FinishInjection(world, "Cannot access the target document.");
    }
    return !completion && !world.injected;
  }
  world.confirmed = true;
  if (world.injections.empty()) {
    return !completion;
  }
  auto& task = world.injections.front();
  if (completion) {
    const auto success = request.FindBool("success");
    if (!success || !task.sent || String(request, "id") != task.nonce ||
        request.contains("events") || request.contains("scriptOffset")) {
      return false;
    }
    if (!*success || task.deadline <= base::TimeTicks::Now()) {
      FinishInjection(world, "Execution failed or the document changed.");
      return true;
    }
    const auto* data = request.FindString("resultJson");
    if (!data || data->size() > kMessageBudget) {
      return false;
    }
    auto value = base::JSONReader::Read(*data, base::JSON_PARSE_RFC, 32);
    if (!value) {
      return false;
    }
    FinishInjection(world, {}, std::move(*value));
  } else if (!task.sent && ready >= task.stage &&
             task.deadline > base::TimeTicks::Now()) {
    task.sent = true;
    world.injected |= task.isolated;
    result.Set("injection", std::move(task.payload));
  }
  return true;
}

}  // namespace

void InstallHostScriptExecutor() {
  extensions::SetExternalScriptingExecutor(&ExecuteInHost);
}

void RevokeSavedWorlds(const std::string& extension_id) {
  std::erase_if(SavedWorlds(), [&](const SavedWorld& item) {
    return item.extension->id() == extension_id;
  });
}

base::DictValue ExchangeContent(content::BrowserContext* context,
                                const base::DictValue& request) {
  auto op = String(request, "op");
  const auto peer = String(request, "session");
  if (peer.empty()) {
    return Failure("missing peer");
  }
  if (op == "network") {
    return NetworkRequest(context, peer, request);
  }
  if (op == "frames") {
    return UpdateFrames(context, peer, request);
  }
  if (op == "prepare") {
    const auto* tab = request.FindDict("tab");
    const bool staged = request.contains("scriptProtocol");
    if (staged && request.FindInt("scriptProtocol") != 2) {
      return Failure("unsupported script protocol");
    }
    if (request.contains("resume") && !request.FindDict("resume")) {
      return Failure("invalid activation");
    }
    return tab ? Prepare(context, peer, *tab, staged,
                         request.FindBool("tabPorts").value_or(false),
                         request.FindBool("userWorlds").value_or(false),
                         request.FindBool("networkDocument").value_or(false),
                         request.FindBool("frameScripts").value_or(false),
                         request.FindBool("programmatic").value_or(false),
                         0, nullptr, request.FindDict("resume"))
               : Failure("missing tab");
  }
  const auto key = String(request, "key");
  auto it = Worlds().find(key);
  if (it == Worlds().end() || it->second->peer != peer) {
    return Failure("no content port for this session");
  }
  World& world = *it->second;
  base::DictValue result;
  result.Set("ok", true);
  if (op == "release") {
    Drop(context, key);
    return result;
  }
  const bool completion = op == "injectionResult";
  if (!world.Live(context) || (op != "exchange" && op != "claim" && !completion)) {
    Drop(context, key);
    return Failure("invalidated content world");
  }
  if (auto* url = request.FindString("url")) {
    const GURL current(*url);
    if (ExtensionApiFrameIdMap::DocumentIdFromString(String(request, "documentId")) !=
            world.source.frame.document_id ||
        !current.is_valid() || !url::Origin::Create(world.url).IsSameOriginWith(current) ||
        !world.HasAccess(current)) {
      Drop(context, key);
      return Failure("unverified document update");
    }
    world.url = current;
    if (world.source.frame.frame_id == 0) {
      world.source.tab.Set("url", current.spec());
    }
  }
  world.seen = base::TimeTicks::Now();
  if (completion) {
    if (!ExchangeInjections(world, request, result, true)) {
      Drop(context, key);
      return Failure("unexpected injection result");
    }
    return result;
  }
  if (op == "claim") {
    // Never release deferred files after a registration was changed or
    // removed, a permission revoked, or a different document took over.
    if (!world.staged || world.restored || !world.loaded || !world.scripts.empty() ||
        !world.script_stream.empty() || request.contains("events") ||
        request.contains("scriptOffset") ||
        ExtensionApiFrameIdMap::DocumentIdFromString(String(request, "documentId")) !=
            world.source.frame.document_id ||
        SelectFiles(context, *world.extension, world.url, world.target, true,
                    world.source.frame.frame_id > 0) !=
            world.files ||
        !world.schedule.Claim(request.FindInt("stage").value_or(-1))) {
      Drop(context, key);
      return Failure("invalid or superseded script phase");
    }
    result.Set("stage", *request.FindInt("stage"));
    return result;
  }
  const bool continuation = request.contains("scriptOffset");
  if (continuation != (world.script_offset != 0) ||
      (continuation && (world.script_stream.empty() ||
                        request.FindInt("scriptOffset") !=
                            static_cast<int>(world.script_offset)))) {
    Drop(context, key);
    return Failure("stale script offset");
  }
  if (!world.loaded) {
    result.Set("pending", true);
    return result;
  }
  if (!world.script_stream.empty()) {
    if (request.contains("events") || request.contains("url")) {
      Drop(context, key);
      return Failure("script transfer cannot contain messages");
    }
    const auto total = world.script_stream.size();
    const auto size = std::min(kScriptPartBytes, total - world.script_offset);
    result.Set("scriptOffset", static_cast<int>(world.script_offset));
    result.Set("scriptBytes", static_cast<int>(total));
    result.Set("scriptPart", base::Base64Encode(
        std::string_view(world.script_stream).substr(world.script_offset, size)));
    world.script_offset += size;
    if (world.script_offset == total) {
      std::string().swap(world.script_stream);
      world.script_offset = 0;
    }
    return result;
  }
  if (!world.scripts.empty()) {
    result.Set("scripts", std::move(world.scripts));
    world.scripts = base::ListValue();
    return result;
  }
  const auto* events = request.FindList("events");
  if (!events || events->size() > 32) {
    return Failure("invalid content message batch");
  }
  if (request.contains("ready") &&
      !ExchangeInjections(world, request, result, false)) {
    Drop(context, key);
    return Failure("invalid programmatic document");
  }
  if (!world.CanMessage() ||
      (world.staged && !world.schedule.started() && !world.injected && !world.restored)) {
    // A deferred phase may wait for a slow document. Renew the lease, but
    // never expose a MessageService endpoint to MAIN or a pending world.
    if (!events->empty()) {
      Drop(context, key);
      return Failure("unbound content port");
    }
    result.Set("events", base::ListValue());
    return result;
  }
  world.bound = true;
  if (!world.saved && request.FindBool("saveContext").value_or(false) &&
      (world.restored || world.schedule.complete()) &&
      world.target == ExecutionWorld::kIsolated && world.tab_ports &&
      world.source.frame.frame_id == 0) {
    auto& saved = SavedWorlds();
    if (saved.size() >= 96) {
      saved.pop_front();
    }
    saved.push_back({Token(), peer, world.extension, world.source.frame.tab_id,
                     world.source.frame.document_id, url::Origin::Create(world.url),
                     world.files});
    world.saved = true;
    result.Set("ticket", saved.back().ticket);
  }
  for (const auto& value : *events) {
    if (!value.is_dict() ||
        !Handle(context, world, value.GetDict())) {
      Drop(context, key);
      return Failure("invalid content message");
    }
  }
  result.Set("events", std::move(world.events));
  world.events = base::ListValue();
  auto encoded = base::WriteJson(result);
  if (!encoded || encoded->size() > 140 * 1024) {
    Drop(context, key);
    return Failure("content response exceeds wire budget");
  }
  return result;
}

std::unique_ptr<MessagePort> HostContentReceiver(
    content::BrowserContext* context, const std::string& extension_id,
    const PortId& port, int tab, int frame, const std::string& document,
    ChannelType type) {
  const auto target = ExtensionApiFrameIdMap::DocumentIdFromString(document);
  if ((!document.empty() && target.is_empty()) ||
      (type != ChannelType::kSendMessage && type != ChannelType::kConnect)) {
    return nullptr;
  }
  World* match = nullptr;
  for (const auto& [key, world] : Worlds()) {
    if (world->CanMessage() && world->bound &&
        world->extension->id() == extension_id &&
        world->source.frame.tab_id == tab && world->Live(context) &&
        ScriptFrameTree::Matches(world->source.frame.frame_id,
                                 world->source.frame.document_id.ToString(), frame,
                                 document.empty() ? std::string() : target.ToString())) {
      if (match) {
        return nullptr;
      }
      match = world.get();
    }
  }
  const bool persistent = type == ChannelType::kConnect;
  if (!match || (persistent && !match->tab_ports) || match->channels.size() >= 32) {
    return nullptr;
  }
  const auto id = Token();
  match->channels.emplace(id, Channel{port, true, persistent,
                                       base::TimeTicks::Now() + kReplyTimeout});
  return std::make_unique<HostPort>(MessageService::Get(context), port, *match, id);
}

void CloseContentWorlds(content::BrowserContext* context) {
  SavedWorlds().clear();
  NetworkDocuments().clear();
  Scopes().clear();
  while (!Worlds().empty()) {
    const std::string key = Worlds().begin()->first;
    Drop(context, key);
  }
}
}  // namespace chromorph
