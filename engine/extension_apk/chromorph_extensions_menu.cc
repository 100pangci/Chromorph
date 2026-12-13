// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Middle-layer port of the Chromium M159 extensions menu view model
// (chrome/browser/ui/extensions/extensions_menu_view_model.cc). The formulas
// below are upstream's; only the browser-product inputs are replaced:
//
//   ToolbarActionsModel::IsRestrictedUrl/IsPolicyBlockedHost
//       -> the same all/extensions rule over the runtime's enabled action set.
//   SitePermissionsHelper::GetSiteInteraction(extension, web_contents)
//       -> PermissionsData::GetPageAccess/GetContentScriptAccess with
//          ExtensionAction::kDefaultTabId (the runtime owns no host tab, so
//          tab-scoped grants and HasBeenBlocked cannot apply).
//   GetFormattedHostForDisplay(web_contents)
//       -> url_formatter over the host URL the loader supplies.
//   TabHelper::SetReloadRequired/IsReloadRequired
//       -> ExtensionsMenuState keyed by origin.

#include "engine/extension_apk/chromorph_extensions_menu.h"

#include <algorithm>
#include <memory>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include "base/base64.h"
#include "base/check.h"
#include "base/i18n/case_conversion.h"
#include "base/json/json_reader.h"
#include "base/json/json_writer.h"
#include "base/memory/raw_ptr.h"
#include "base/memory/scoped_refptr.h"
#include "base/strings/strcat.h"
#include "base/strings/utf_string_conversions.h"
#include "base/values.h"
#include "chrome/grit/generated_resources.h"
#include "components/url_formatter/elide_url.h"
#include "content/public/browser/browser_context.h"
#include "content/public/browser/browser_thread.h"
#include "extensions/browser/extension_action.h"
#include "extensions/browser/extension_action_icon_factory.h"
#include "extensions/browser/extension_action_manager.h"
#include "extensions/browser/extension_prefs.h"
#include "extensions/browser/extension_registry.h"
#include "extensions/browser/extension_system.h"
#include "extensions/browser/management_policy.h"
#include "extensions/browser/permissions/scripting_permissions_modifier.h"
#include "extensions/browser/permissions/site_permissions_helper.h"
#include "extensions/browser/permissions_manager.h"
#include "extensions/common/extension.h"
#include "extensions/common/permissions/permissions_data.h"
#include "ui/base/l10n/l10n_util.h"
#include "ui/gfx/codec/png_codec.h"
#include "ui/gfx/image/image.h"
#include "third_party/skia/include/core/SkBitmap.h"
#include "ui/strings/grit/ui_strings.h"
#include "url/gurl.h"
#include "url/origin.h"

namespace chromorph {
namespace {

using extensions::Extension;
using extensions::ExtensionAction;
using extensions::ExtensionActionManager;
using extensions::ExtensionPrefs;
using extensions::ExtensionRegistry;
using extensions::ExtensionSystem;
using extensions::ManagementPolicy;
using extensions::PermissionsData;
using extensions::PermissionsManager;
using extensions::ScriptingPermissionsModifier;
using extensions::SitePermissionsHelper;

// Mirrors ExtensionsMenuViewModel::ControlState::Status and the value the
// loader's ExtensionsMenuTypes.ControlState.Status re-declares.
constexpr int kControlHidden = 0;
constexpr int kControlDisabled = 1;
constexpr int kControlEnabled = 2;

// Mirrors ExtensionsMenuViewModel::OptionalSection.
constexpr int kOptionalHostAccessRequests = 0;
constexpr int kOptionalNone = 1;
constexpr int kOptionalReloadPage = 2;

enum class SiteInteraction {
  kNone,
  kGranted,
  kWithheld,
  // activeTab access; only observable through PermissionsManager without a
  // live tab, where the one-time grant itself cannot be materialized.
  kActiveTab,
};

enum class MainPageState {
  kRestrictedSite,
  kPolicyBlockedSite,
  kUserBlockedSite,
  kUserCustomizedSite,
};

struct ControlState {
  int status = kControlHidden;
  std::u16string text;
  std::u16string accessible_name;
  std::u16string tooltip_text;
  bool is_on = false;
  // PNG of the icon, already base64 encoded. Only the action button and the
  // site permissions page header carry an icon upstream.
  std::string icon_png_base64;
};

struct ExtensionSitePermissionsState {
  std::u16string extension_name;
  std::string icon_png_base64;
  ControlState on_click_option;
  ControlState on_site_option;
  ControlState on_all_sites_option;
  ControlState show_requests_toggle;
  url::Origin origin;
};

struct MenuEntryState {
  std::string id;
  bool has_popup = false;
  bool is_enterprise = false;
  ControlState action_button;
  ControlState context_menu_button;
  ControlState site_access_toggle;
  ControlState site_permissions_button;
  std::optional<ExtensionSitePermissionsState> site_permissions;
  url::Origin origin;
};

struct SiteSettingsState {
  std::u16string label;
  bool has_tooltip = false;
  ControlState toggle;
};

struct MenuContext {
  raw_ptr<content::BrowserContext> browser_context = nullptr;
  raw_ptr<ExtensionRegistry> registry = nullptr;
  raw_ptr<ExtensionActionManager> action_manager = nullptr;
  raw_ptr<PermissionsManager> permissions_manager = nullptr;
  raw_ptr<ManagementPolicy> policy = nullptr;
  raw_ptr<ExtensionPrefs> prefs = nullptr;
  bool has_url = false;
  GURL url;
  url::Origin origin;
  // Enabled extensions with a real manifest action, sorted by name; this is
  // the runtime's equivalent of ToolbarActionsModel::action_ids().
  std::vector<scoped_refptr<const Extension>> actions;
  std::vector<std::string> action_ids;
};

std::string Serialize(base::DictValue dict) {
  std::optional<std::string> json =
      base::WriteJson(base::Value(std::move(dict)));
  return json.value_or(R"({"ok":false,"detail":"json serialization failed"})");
}

std::string ErrorJson(std::string_view code, std::string_view detail) {
  base::DictValue dict;
  dict.Set("ok", false);
  dict.Set("code", code);
  dict.Set("detail", detail);
  return Serialize(std::move(dict));
}

std::string MutationReply(bool applied, bool reload_required) {
  base::DictValue dict;
  dict.Set("ok", true);
  dict.Set("applied", applied);
  dict.Set("reload_required", reload_required);
  return Serialize(std::move(dict));
}

std::optional<base::DictValue> ParseRequest(const std::string& request,
                                            std::string* error) {
  std::optional<base::Value> parsed =
      base::JSONReader::Read(request, base::JSON_PARSE_RFC);
  if (!parsed || !parsed->is_dict()) {
    *error = "request is not a JSON object";
    return std::nullopt;
  }
  return std::move(parsed->GetDict());
}

std::string EncodeIcon(const gfx::Image& icon) {
  if (icon.IsEmpty()) {
    return std::string();
  }
  std::optional<std::vector<uint8_t>> png =
      gfx::PNGCodec::EncodeBGRASkBitmap(icon.AsBitmap(),
                                        /*discard_transparency=*/false);
  return png ? base::Base64Encode(*png) : std::string();
}

void SetControlState(base::DictValue* target, const ControlState& state) {
  target->Set("status", state.status);
  target->Set("text", base::UTF16ToUTF8(state.text));
  target->Set("accessible_name",
              base::UTF16ToUTF8(state.accessible_name));
  target->Set("tooltip_text", base::UTF16ToUTF8(state.tooltip_text));
  target->Set("is_on", state.is_on);
  if (!state.icon_png_base64.empty()) {
    target->Set("icon_png_base64", state.icon_png_base64);
  }
}

base::DictValue ControlStateToDict(const ControlState& state) {
  base::DictValue dict;
  SetControlState(&dict, state);
  return dict;
}

// Mirrors extensions::ui_util::GetFormattedHostForDisplay.
std::u16string GetFormattedHostForDisplay(const GURL& url) {
  GURL::Replacements replacements;
  replacements.ClearQuery();
  replacements.ClearRef();
  GURL fixed_url = url.ReplaceComponents(replacements);
  return url_formatter::FormatUrlForDisplayOmitSchemePathAndTrivialSubdomains(
      fixed_url);
}

bool IsEnterpriseExtension(const ManagementPolicy& policy,
                           const Extension& extension) {
  return !policy.UserMayModifySettings(&extension, nullptr) ||
         policy.MustRemainInstalled(&extension, nullptr);
}

// ToolbarActionsModel::IsRestrictedUrl: a site is restricted only when every
// toolbar action's extension considers it restricted. With no actions the site
// is not restricted.
bool IsRestrictedUrl(const MenuContext& context, const GURL& url) {
  // Without a host tab URL every site-level control is hidden; treat the
  // absent URL as restricted rather than feeding an invalid GURL into
  // PermissionsData.
  if (!url.is_valid()) {
    return true;
  }
  if (context.action_ids.empty()) {
    return false;
  }
  for (const scoped_refptr<const Extension>& extension : context.actions) {
    if (!extension->permissions_data()->IsRestrictedUrl(url,
                                                        /*error=*/nullptr)) {
      return false;
    }
  }
  return true;
}

// ToolbarActionsModel::IsPolicyBlockedHost, including its enterprise-extension
// exemption.
bool IsPolicyBlockedHost(const MenuContext& context, const GURL& url) {
  if (context.action_ids.empty()) {
    return false;
  }
  for (const scoped_refptr<const Extension>& extension : context.actions) {
    if (IsEnterpriseExtension(*context.policy, *extension)) {
      continue;
    }
    if (!extension->permissions_data()->IsPolicyBlockedHost(url)) {
      return false;
    }
  }
  return true;
}

MainPageState GetMainPageState(const MenuContext& context) {
  if (IsRestrictedUrl(context, context.url)) {
    return MainPageState::kRestrictedSite;
  }
  if (IsPolicyBlockedHost(context, context.url)) {
    return MainPageState::kPolicyBlockedSite;
  }
  if (context.permissions_manager->GetUserSiteSetting(context.origin) ==
      PermissionsManager::UserSiteSetting::kBlockAllExtensions) {
    return MainPageState::kUserBlockedSite;
  }
  return MainPageState::kUserCustomizedSite;
}

// SitePermissionsHelper::GetSiteInteraction with the runtime's default tab id
// in place of a live tab. The real tab could additionally report a one-time
// activeTab grant and blocked actions; neither exists without a host tab, so
// the persisted page/script access is the complete input here.
SiteInteraction GetSiteInteraction(const MenuContext& context,
                                   const Extension& extension) {
  if (!context.has_url) {
    return SiteInteraction::kNone;
  }
  const int tab_id = ExtensionAction::kDefaultTabId;
  PermissionsData::PageAccess page_access =
      extension.permissions_data()->GetPageAccess(context.url, tab_id,
                                                  /*error=*/nullptr);
  PermissionsData::PageAccess script_access =
      extension.permissions_data()->GetContentScriptAccess(
          context.url, tab_id, /*error=*/nullptr);

  if (page_access == PermissionsData::PageAccess::kAllowed ||
      script_access == PermissionsData::PageAccess::kAllowed) {
    return SiteInteraction::kGranted;
  }
  if (page_access == PermissionsData::PageAccess::kWithheld ||
      script_access == PermissionsData::PageAccess::kWithheld) {
    return SiteInteraction::kWithheld;
  }
  if (context.permissions_manager->HasActiveTabAndCanAccess(
          extension, context.url)) {
    return SiteInteraction::kActiveTab;
  }
  return SiteInteraction::kNone;
}

// ExtensionsMenuViewModel helpers.

bool CanUserCustomizeExtensionSiteAccess(const MenuContext& context,
                                         const Extension& extension) {
  if (!context.has_url) {
    return false;
  }
  if (IsRestrictedUrl(context, context.url)) {
    return false;
  }
  if (extension.permissions_data()->IsPolicyBlockedHost(context.url)) {
    return false;
  }
  if (context.policy->HasEnterpriseForcedAccess(extension)) {
    return false;
  }
  // The extension wants site access if it at least wants "on click" access.
  if (!context.permissions_manager->CanUserSelectSiteAccess(
          extension, context.url, PermissionsManager::UserSiteAccess::kOnClick)) {
    return false;
  }
  return context.permissions_manager->GetUserSiteSetting(context.origin) ==
         PermissionsManager::UserSiteSetting::kCustomizeByExtension;
}

int GetSitePermissionsButtonStatus(const MenuContext& context,
                                   const Extension& extension,
                                   bool is_enterprise,
                                   SiteInteraction site_interaction) {
  // Button is hidden when site is restricted.
  if (IsRestrictedUrl(context, context.url)) {
    return kControlHidden;
  }
  // Button is disabled when site is blocked by policy.
  if (extension.permissions_data()->IsPolicyBlockedHost(context.url)) {
    return kControlDisabled;
  }

  PermissionsManager::UserSiteSetting user_site_setting =
      context.permissions_manager->GetUserSiteSetting(context.origin);

  if (is_enterprise) {
    // Hidden when an enterprise extension has no granted access on a
    // user-blocked site; otherwise disabled.
    if (user_site_setting ==
            PermissionsManager::UserSiteSetting::kBlockAllExtensions &&
        site_interaction == SiteInteraction::kNone) {
      return kControlHidden;
    }
    return kControlDisabled;
  }

  if (user_site_setting ==
      PermissionsManager::UserSiteSetting::kBlockAllExtensions) {
    return kControlHidden;
  }

  if (CanUserCustomizeExtensionSiteAccess(context, extension)) {
    return kControlEnabled;
  }
  return kControlDisabled;
}

std::u16string GetSitePermissionsButtonText(const MenuContext& context,
                                            const Extension& extension,
                                            SiteInteraction site_interaction) {
  if (site_interaction == SiteInteraction::kNone) {
    return l10n_util::GetStringUTF16(
        IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_NONE);
  }
  if (IsRestrictedUrl(context, context.url)) {
    return l10n_util::GetStringUTF16(
        IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_NONE);
  }

  int label_id = IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_ON_CLICK;
  switch (context.permissions_manager->GetUserSiteAccess(extension,
                                                         context.url)) {
    case PermissionsManager::UserSiteAccess::kOnClick:
      label_id =
          IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_ON_CLICK;
      break;
    case PermissionsManager::UserSiteAccess::kOnSite:
      label_id = IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_ON_SITE;
      break;
    case PermissionsManager::UserSiteAccess::kOnAllSites:
      label_id =
          IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_ON_ALL_SITES;
      break;
  }
  return l10n_util::GetStringUTF16(label_id);
}

std::u16string GetSitePermissionsButtonTooltip(
    bool is_enterprise,
    SiteInteraction site_interaction) {
  if (is_enterprise) {
    return l10n_util::GetStringUTF16(
        IDS_EXTENSIONS_MENU_MAIN_PAGE_ENTERPRISE_EXTENSION_SITE_ACCESS_TOOLTIP);
  }
  if (site_interaction == SiteInteraction::kNone) {
    return std::u16string();
  }
  return l10n_util::GetStringUTF16(
      IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_TOOLTIP);
}

std::u16string GetSitePermissionsButtonAccName(bool is_enterprise,
                                               SiteInteraction site_interaction,
                                               const std::u16string& text) {
  if (is_enterprise) {
    return l10n_util::GetStringFUTF16(
        IDS_EXTENSIONS_MENU_MAIN_PAGE_ENTERPRISE_EXTENSION_SITE_ACCESS_ACCESSIBLE_NAME,
        text);
  }
  if (site_interaction == SiteInteraction::kNone) {
    return text;
  }
  return l10n_util::GetStringFUTF16(
      IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_SITE_ACCESS_ACCESSIBLE_NAME,
      text);
}

ControlState GetSitePermissionsButtonState(const MenuContext& context,
                                           const Extension& extension,
                                           bool is_enterprise,
                                           SiteInteraction site_interaction) {
  ControlState state;
  state.status = GetSitePermissionsButtonStatus(context, extension,
                                                is_enterprise, site_interaction);
  state.text =
      GetSitePermissionsButtonText(context, extension, site_interaction);
  state.accessible_name = GetSitePermissionsButtonAccName(
      is_enterprise, site_interaction, state.text);
  state.tooltip_text =
      GetSitePermissionsButtonTooltip(is_enterprise, site_interaction);
  return state;
}

std::u16string GetSiteAccessToggleTooltip(bool is_on) {
  return l10n_util::GetStringUTF16(
      is_on ? IDS_EXTENSIONS_MENU_EXTENSION_SITE_ACCESS_TOGGLE_ON_TOOLTIP
            : IDS_EXTENSIONS_MENU_EXTENSION_SITE_ACCESS_TOGGLE_OFF_TOOLTIP);
}

ControlState GetSiteAccessToggleState(const MenuContext& context,
                                      const Extension& extension,
                                      SiteInteraction site_interaction) {
  ControlState state;
  state.status = CanUserCustomizeExtensionSiteAccess(context, extension)
                     ? kControlEnabled
                     : kControlHidden;

  bool is_restricted_url =
      context.has_url &&
      extension.permissions_data()->IsRestrictedUrl(context.url,
                                                    /*error=*/nullptr);
  if (!context.has_url || is_restricted_url) {
    state.is_on = false;
  } else {
    PermissionsManager::UserSiteAccess site_access =
        context.permissions_manager->GetUserSiteAccess(extension,
                                                       context.url);
    state.is_on =
        (site_access != PermissionsManager::UserSiteAccess::kOnClick) ||
        (site_interaction == SiteInteraction::kGranted);
  }
  state.tooltip_text = GetSiteAccessToggleTooltip(state.is_on);
  return state;
}

std::u16string GetShowRequestsToggleAccessibleName(bool is_toggle_on) {
  return l10n_util::GetStringUTF16(
      is_toggle_on
          ? IDS_EXTENSIONS_MENU_SITE_PERMISSIONS_PAGE_SHOW_REQUESTS_TOGGLE_ON
          : IDS_EXTENSIONS_MENU_SITE_PERMISSIONS_PAGE_SHOW_REQUESTS_TOGGLE_OFF);
}

ExtensionSitePermissionsState GetExtensionSitePermissionsState(
    const MenuContext& context,
    const Extension& extension,
    const std::string& icon_png_base64) {
  PermissionsManager::UserSiteAccess site_access =
      context.permissions_manager->GetUserSiteAccess(extension, context.url);

  ControlState on_click_option;
  on_click_option.status = kControlEnabled;
  on_click_option.text = l10n_util::GetStringUTF16(
      IDS_EXTENSIONS_MENU_SITE_PERMISSIONS_PAGE_SITE_ACCESS_ON_CLICK_TEXT);
  on_click_option.is_on =
      site_access == PermissionsManager::UserSiteAccess::kOnClick;

  ControlState on_site_option;
  on_site_option.status =
      context.permissions_manager->CanUserSelectSiteAccess(
          extension, context.url, PermissionsManager::UserSiteAccess::kOnSite)
          ? kControlEnabled
          : kControlDisabled;
  // Upstream calls GetSiteAccessOptionText(kOnSite) with the default empty
  // current site; keep the same substitution (the layout supplies the static
  // label on Android).
  on_site_option.text = l10n_util::GetStringFUTF16(
      IDS_EXTENSIONS_MENU_SITE_PERMISSIONS_PAGE_SITE_ACCESS_ON_SITE_TEXT,
      std::u16string());
  on_site_option.is_on =
      site_access == PermissionsManager::UserSiteAccess::kOnSite;

  ControlState on_all_sites_option;
  on_all_sites_option.status =
      context.permissions_manager->CanUserSelectSiteAccess(
          extension, context.url,
          PermissionsManager::UserSiteAccess::kOnAllSites)
          ? kControlEnabled
          : kControlDisabled;
  on_all_sites_option.text = l10n_util::GetStringUTF16(
      IDS_EXTENSIONS_MENU_SITE_PERMISSIONS_PAGE_SITE_ACCESS_ON_ALL_SITES_TEXT);
  on_all_sites_option.is_on =
      site_access == PermissionsManager::UserSiteAccess::kOnAllSites;

  SitePermissionsHelper permissions_helper(context.browser_context);
  bool show_requests_on =
      permissions_helper.ShowAccessRequestsInToolbar(extension.id());

  ControlState show_requests_toggle;
  show_requests_toggle.status = kControlEnabled;
  show_requests_toggle.accessible_name =
      GetShowRequestsToggleAccessibleName(show_requests_on);
  show_requests_toggle.is_on = show_requests_on;

  ExtensionSitePermissionsState state;
  state.extension_name = base::UTF8ToUTF16(extension.name());
  state.icon_png_base64 = icon_png_base64;
  state.on_click_option = std::move(on_click_option);
  state.on_site_option = std::move(on_site_option);
  state.on_all_sites_option = std::move(on_all_sites_option);
  state.show_requests_toggle = std::move(show_requests_toggle);
  state.origin = context.origin;
  return state;
}

bool IsActionPinned(const MenuContext& context, const std::string& id) {
  extensions::ExtensionIdList pinned = context.prefs->GetPinnedExtensions();
  return std::find(pinned.begin(), pinned.end(), id) != pinned.end();
}

std::u16string GetContextMenuAccessibleName(
    bool is_pinned,
    const std::u16string& extension_name) {
  int tooltip_id =
      is_pinned
          ? IDS_EXTENSIONS_MENU_EXTENSION_CONTEXT_MENU_BUTTON_PINNED_ACCESSIBLE_NAME
          : IDS_EXTENSIONS_MENU_EXTENSION_CONTEXT_MENU_BUTTON_ACCESSIBLE_NAME;
  return l10n_util::GetStringFUTF16(tooltip_id, extension_name);
}

// ExtensionActionViewModel::GetTooltip for a live tab, with the runtime's
// adapted site interaction and user site setting.
std::u16string GetActionTooltip(const MenuContext& context,
                                const Extension& extension,
                                const ExtensionAction& action,
                                SiteInteraction site_interaction) {
  std::u16string action_name = base::UTF8ToUTF16(extension.name());
  std::u16string action_title =
      base::UTF8ToUTF16(action.GetTitle(ExtensionAction::kDefaultTabId));
  std::u16string tooltip = action_title.empty() ? action_name : action_title;
  if (!context.has_url) {
    return tooltip;
  }

  PermissionsManager::UserSiteSetting site_setting =
      context.permissions_manager->GetUserSiteSetting(context.origin);
  int tooltip_site_access_id = -1;
  switch (site_interaction) {
    case SiteInteraction::kGranted:
      tooltip_site_access_id =
          IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_BUTTON_HAS_ACCESS_TOOLTIP;
      break;
    case SiteInteraction::kWithheld:
    case SiteInteraction::kActiveTab:
      tooltip_site_access_id =
          site_setting == PermissionsManager::UserSiteSetting::kBlockAllExtensions
              ? IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_BUTTON_BLOCKED_ACCESS_TOOLTIP
              : IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_BUTTON_REQUESTS_TOOLTIP;
      break;
    case SiteInteraction::kNone:
      if (site_setting ==
          PermissionsManager::UserSiteSetting::kBlockAllExtensions) {
        tooltip_site_access_id =
            IDS_EXTENSIONS_MENU_MAIN_PAGE_EXTENSION_BUTTON_BLOCKED_ACCESS_TOOLTIP;
      }
      break;
  }

  if (tooltip_site_access_id == -1) {
    return tooltip;
  }
  return base::StrCat(
      {tooltip, u"\n", l10n_util::GetStringUTF16(tooltip_site_access_id)});
}

ControlState GetActionButtonState(const MenuContext& context,
                                  const Extension& extension,
                                  ExtensionAction& action,
                                  SiteInteraction site_interaction) {
  ControlState state;
  state.text = base::UTF8ToUTF16(extension.name());
  state.accessible_name = state.text;
  state.tooltip_text =
      GetActionTooltip(context, extension, action, site_interaction);

  bool enabled =
      action.GetIsVisible(ExtensionAction::kDefaultTabId) ||
      site_interaction == SiteInteraction::kWithheld ||
      site_interaction == SiteInteraction::kActiveTab;
  state.status = enabled ? kControlEnabled : kControlDisabled;

  extensions::ExtensionActionIconFactory icon_factory(&extension, &action,
                                                      nullptr);
  const gfx::Image icon =
      icon_factory.GetIcon(ExtensionAction::kDefaultTabId);
  state.icon_png_base64 = EncodeIcon(icon);
  return state;
}

ControlState GetContextMenuButtonState(const MenuContext& context,
                                       const Extension& extension) {
  bool is_pinned = IsActionPinned(context, extension.id());
  ControlState state;
  state.accessible_name = GetContextMenuAccessibleName(
      is_pinned, base::UTF8ToUTF16(extension.name()));
  state.is_on = is_pinned;
  return state;
}

MenuEntryState GetMenuEntryState(const MenuContext& context,
                                 const Extension& extension,
                                 ExtensionAction& action) {
  SiteInteraction site_interaction =
      GetSiteInteraction(context, extension);
  bool is_enterprise =
      context.policy->HasEnterpriseForcedAccess(extension);

  MenuEntryState entry;
  entry.id = extension.id();
  entry.has_popup = action.HasPopup(ExtensionAction::kDefaultTabId);
  entry.is_enterprise = is_enterprise;
  entry.action_button =
      GetActionButtonState(context, extension, action, site_interaction);
  entry.context_menu_button =
      GetContextMenuButtonState(context, extension);
  entry.site_access_toggle =
      GetSiteAccessToggleState(context, extension, site_interaction);
  entry.site_permissions_button = GetSitePermissionsButtonState(
      context, extension, is_enterprise, site_interaction);

  // If the site permissions button is visible, its accessible name is appended
  // to the action button's.
  if (entry.site_permissions_button.status != kControlHidden &&
      !entry.site_permissions_button.accessible_name.empty()) {
    entry.action_button.accessible_name = l10n_util::GetStringFUTF16(
        IDS_CONCAT_TWO_STRINGS_WITH_COMMA,
        entry.action_button.accessible_name,
        entry.site_permissions_button.accessible_name);
  }

  if (context.has_url &&
      CanUserCustomizeExtensionSiteAccess(context, extension)) {
    entry.site_permissions = GetExtensionSitePermissionsState(
        context, extension, entry.action_button.icon_png_base64);
  }
  if (context.has_url) {
    entry.origin = context.origin;
  }
  return entry;
}

SiteSettingsState GetSiteSettingsState(const MenuContext& context) {
  SiteSettingsState state;
  if (!context.has_url) {
    state.toggle.status = kControlHidden;
    return state;
  }

  bool has_enterprise_extensions = std::any_of(
      context.actions.begin(), context.actions.end(),
      [&context](const scoped_refptr<const Extension>& extension) {
        return context.policy->HasEnterpriseForcedAccess(*extension);
      });

  std::u16string current_site = GetFormattedHostForDisplay(context.url);
  switch (GetMainPageState(context)) {
    case MainPageState::kRestrictedSite:
      state.label = l10n_util::GetStringFUTF16(
          IDS_EXTENSIONS_MENU_SITE_SETTINGS_NOT_ALLOWED_LABEL, current_site);
      state.has_tooltip = false;
      state.toggle.status = kControlHidden;
      state.toggle.is_on = false;
      break;
    case MainPageState::kPolicyBlockedSite:
      state.label = l10n_util::GetStringFUTF16(
          IDS_EXTENSIONS_MENU_SITE_SETTINGS_NOT_ALLOWED_LABEL, current_site);
      state.has_tooltip = has_enterprise_extensions;
      state.toggle.status = kControlHidden;
      state.toggle.is_on = false;
      break;
    case MainPageState::kUserBlockedSite:
      state.label = l10n_util::GetStringFUTF16(
          IDS_EXTENSIONS_MENU_SITE_SETTINGS_LABEL, current_site);
      state.has_tooltip = has_enterprise_extensions;
      state.toggle.status = kControlEnabled;
      state.toggle.is_on = false;
      state.toggle.tooltip_text = l10n_util::GetStringUTF16(
          IDS_EXTENSIONS_MENU_SITE_SETTINGS_TOGGLE_OFF_TOOLTIP);
      break;
    case MainPageState::kUserCustomizedSite:
      state.label = l10n_util::GetStringFUTF16(
          IDS_EXTENSIONS_MENU_SITE_SETTINGS_LABEL, current_site);
      state.has_tooltip = false;
      state.toggle.status = kControlEnabled;
      state.toggle.is_on = true;
      state.toggle.tooltip_text = l10n_util::GetStringUTF16(
          IDS_EXTENSIONS_MENU_SITE_SETTINGS_TOGGLE_ON_TOOLTIP);
      break;
  }
  return state;
}

int GetOptionalSection(const MenuContext& context,
                       const ExtensionsMenuState& menu_state) {
  if (!context.has_url) {
    return kOptionalNone;
  }
  MainPageState page_state = GetMainPageState(context);
  if (page_state == MainPageState::kUserBlockedSite) {
    return menu_state.IsReloadRequired(context.origin) ? kOptionalReloadPage
                                                       : kOptionalNone;
  }
  if (page_state == MainPageState::kUserCustomizedSite) {
    return menu_state.IsReloadRequired(context.origin)
               ? kOptionalReloadPage
               : kOptionalHostAccessRequests;
  }
  return kOptionalNone;
}

// Builds the shared context for one request. `url_string` is the host tab URL
// supplied by the loader; an empty or invalid URL still lists the actions but
// hides every site control, mirroring the Android bridge's null-web-contents
// tolerance.
bool BuildMenuContext(content::BrowserContext* browser_context,
                      const std::string& url_string,
                      MenuContext* context,
                      std::string* error) {
  context->browser_context = browser_context;
  context->registry = ExtensionRegistry::Get(browser_context);
  context->action_manager = ExtensionActionManager::Get(browser_context);
  context->permissions_manager = PermissionsManager::Get(browser_context);
  context->prefs = ExtensionPrefs::Get(browser_context);
  ExtensionSystem* extension_system = ExtensionSystem::Get(browser_context);
  context->policy =
      extension_system ? extension_system->management_policy() : nullptr;

  if (!context->registry || !context->action_manager ||
      !context->permissions_manager || !context->prefs || !context->policy) {
    *error = "extension menu services are unavailable";
    return false;
  }

  if (!url_string.empty()) {
    GURL url(url_string);
    if (url.is_valid()) {
      context->has_url = true;
      context->url = url;
      context->origin = url::Origin::Create(url);
    }
  }

  const extensions::ExtensionSet& enabled =
      context->registry->enabled_extensions();
  context->actions.reserve(enabled.size());
  for (const scoped_refptr<const Extension>& extension : enabled) {
    if (!context->action_manager->GetExtensionAction(*extension)) {
      continue;
    }
    context->actions.push_back(extension);
    context->action_ids.push_back(extension->id());
  }
  std::sort(context->actions.begin(), context->actions.end(),
            [](const scoped_refptr<const Extension>& a,
               const scoped_refptr<const Extension>& b) {
              return base::i18n::ToLower(base::UTF8ToUTF16(a->name())) <
                     base::i18n::ToLower(base::UTF8ToUTF16(b->name()));
            });
  return true;
}

const Extension* FindEnabledExtension(const MenuContext& context,
                                      const std::string& id) {
  return context.registry->enabled_extensions().GetByID(id);
}

const Extension* FindInstalledExtension(const MenuContext& context,
                                        const std::string& id) {
  return context.registry->GetInstalledExtension(id);
}

// Parses the optional "url" field and the required "origin" field of a
// mutation. The two must agree so a stale menu cannot change another origin's
// access. Returns the URL to operate on.
bool ResolveOriginAndUrl(const base::DictValue& request,
                         url::Origin* origin,
                         GURL* url,
                         std::string* error) {
  const std::string* origin_string = request.FindString("origin");
  if (!origin_string || origin_string->empty()) {
    *error = "request needs a non-empty origin";
    return false;
  }
  url::Origin parsed_origin =
      url::Origin::Create(GURL(*origin_string));
  if (parsed_origin.opaque() ||
      !parsed_origin.GetURL().is_valid()) {
    *error = "origin is not a valid tuple origin";
    return false;
  }

  GURL parsed_url = parsed_origin.GetURL();
  if (const std::string* url_string = request.FindString("url")) {
    GURL candidate(*url_string);
    if (candidate.is_valid()) {
      if (!parsed_origin.IsSameOriginWith(url::Origin::Create(candidate))) {
        *error = "url does not match the requested origin";
        return false;
      }
      parsed_url = candidate;
    }
  }
  *origin = std::move(parsed_origin);
  *url = std::move(parsed_url);
  return true;
}

// Core of SitePermissionsHelper::UpdateSiteAccess for the runtime's tabless
// profile. The origin comparison is done by the caller through
// ResolveOriginAndUrl; ActiveTabPermissionGranter and
// RunBlockActionsIfNeeded are skipped because both require a WebContents.
// Returns false only when a documented precondition fails.
bool ApplyUpdateSiteAccess(const MenuContext& context,
                           ExtensionsMenuState* menu_state,
                           const Extension& extension,
                           const GURL& url,
                           const url::Origin& expected_origin,
                           PermissionsManager::UserSiteAccess new_access,
                           bool* reload_required,
                           std::string* error) {
  if (!expected_origin.IsSameOriginWith(url::Origin::Create(url))) {
    *error = "origin changed before the update was applied";
    return false;
  }
  if (extension.permissions_data()->IsRestrictedUrl(url,
                                                    /*error=*/nullptr)) {
    return true;
  }

  PermissionsManager* permissions_manager = context.permissions_manager;
  PermissionsManager::UserSiteAccess current_access =
      permissions_manager->GetUserSiteAccess(extension, url);
  if (new_access == current_access) {
    return true;
  }

  if (!permissions_manager->CanAffectExtension(extension)) {
    *error = "extension cannot have its site access affected";
    return false;
  }
  if (!permissions_manager->CanUserSelectSiteAccess(extension, url,
                                                    new_access)) {
    *error = "site access is not selectable for this extension";
    return false;
  }

  // Preserve broad access so toggling back on can restore it.
  if (current_access == PermissionsManager::UserSiteAccess::kOnAllSites) {
    permissions_manager->AddExtensionToPreviousBroadSiteAccessSet(
        extension.id());
  } else {
    permissions_manager->RemoveExtensionFromPreviousBroadSiteAccessSet(
        extension.id());
  }

  ScriptingPermissionsModifier modifier(context.browser_context,
                                        base::WrapRefCounted(&extension));
  switch (new_access) {
    case PermissionsManager::UserSiteAccess::kOnClick:
      if (permissions_manager->HasBroadGrantedHostPermissions(extension)) {
        modifier.RemoveBroadGrantedHostPermissions();
      }
      // No-op when host permissions are already withheld.
      modifier.SetWithholdHostPermissions(true);
      if (permissions_manager->HasGrantedHostPermission(extension, url)) {
        modifier.RemoveGrantedHostPermission(url);
      }
      break;
    case PermissionsManager::UserSiteAccess::kOnSite:
      if (permissions_manager->HasBroadGrantedHostPermissions(extension)) {
        modifier.RemoveBroadGrantedHostPermissions();
      }
      modifier.SetWithholdHostPermissions(true);
      if (!permissions_manager->HasGrantedHostPermission(extension, url)) {
        modifier.GrantHostPermission(url);
      }
      break;
    case PermissionsManager::UserSiteAccess::kOnAllSites:
      modifier.SetWithholdHostPermissions(false);
      break;
  }

  if (new_access == PermissionsManager::UserSiteAccess::kOnClick) {
    // The real tab would also clear its activeTab grant and require a reload;
    // only the reload requirement is representable without a WebContents.
    *reload_required = true;
    menu_state->MarkReloadRequired(expected_origin);
  }
  return true;
}

std::string HandleState(const MenuContext& context,
                        ExtensionsMenuState* menu_state) {
  base::DictValue response;
  response.Set("ok", true);
  response.Set("url", context.has_url ? context.url.spec() : std::string());
  response.Set("origin",
               context.has_url ? context.origin.Serialize() : std::string());
  response.Set("optional_section", GetOptionalSection(context, *menu_state));

  base::ListValue entries;
  for (const scoped_refptr<const Extension>& extension : context.actions) {
    ExtensionAction* action =
        context.action_manager->GetExtensionAction(*extension);
    if (!action) {
      continue;
    }
    MenuEntryState entry = GetMenuEntryState(context, *extension, *action);
    base::DictValue row;
    row.Set("id", entry.id);
    row.Set("has_action", true);
    row.Set("has_popup", entry.has_popup);
    row.Set("is_enterprise", entry.is_enterprise);
    row.Set("origin", context.has_url ? entry.origin.Serialize()
                                      : std::string());
    row.Set("action_button", ControlStateToDict(entry.action_button));
    row.Set("context_menu_button",
            ControlStateToDict(entry.context_menu_button));
    row.Set("site_access_toggle",
            ControlStateToDict(entry.site_access_toggle));
    row.Set("site_permissions_button",
            ControlStateToDict(entry.site_permissions_button));
    if (entry.site_permissions) {
      const ExtensionSitePermissionsState& permissions =
          *entry.site_permissions;
      base::DictValue permissions_dict;
      permissions_dict.Set("extension_name",
                           base::UTF16ToUTF8(permissions.extension_name));
      permissions_dict.Set("icon_png_base64", permissions.icon_png_base64);
      permissions_dict.Set("on_click",
                           ControlStateToDict(permissions.on_click_option));
      permissions_dict.Set("on_site",
                           ControlStateToDict(permissions.on_site_option));
      permissions_dict.Set("on_all_sites",
                           ControlStateToDict(permissions.on_all_sites_option));
      permissions_dict.Set(
          "show_requests_toggle",
          ControlStateToDict(permissions.show_requests_toggle));
      permissions_dict.Set("origin", permissions.origin.Serialize());
      row.Set("site_permissions", std::move(permissions_dict));
    }
    entries.Append(std::move(row));
  }
  response.Set("entries", std::move(entries));

  SiteSettingsState site_settings = GetSiteSettingsState(context);
  base::DictValue settings;
  settings.Set("label", base::UTF16ToUTF8(site_settings.label));
  settings.Set("has_tooltip", site_settings.has_tooltip);
  settings.Set("toggle", ControlStateToDict(site_settings.toggle));
  response.Set("site_settings", std::move(settings));

  // PermissionsManager only creates host access requests for a live tab, so
  // the runtime's request list is always empty. The optional section still
  // follows upstream: it selects the requests section on user-customized
  // sites and the binder hides it while the list is empty.
  base::ListValue host_access_requests;
  response.Set("host_access_requests", std::move(host_access_requests));
  return Serialize(std::move(response));
}

std::string HandleToggle(const MenuContext& context,
                         ExtensionsMenuState* menu_state,
                         const base::DictValue& request) {
  const std::string* id = request.FindString("id");
  const std::optional<bool> is_on = request.FindBool("is_on");
  if (!id || id->empty() || !is_on.has_value()) {
    return ErrorJson("INVALID_ARGUMENT", "toggle needs id and is_on");
  }
  const Extension* extension = FindEnabledExtension(context, *id);
  if (!extension) {
    return ErrorJson("NOT_FOUND", "no enabled extension has id " + *id);
  }

  url::Origin origin;
  GURL url;
  std::string error;
  if (!ResolveOriginAndUrl(request, &origin, &url, &error)) {
    return ErrorJson("INVALID_ARGUMENT", error);
  }
  // A mutation may arrive without the page URL; the origin still identifies
  // the site the menu acted on, so bind the context to it for this operation.
  MenuContext operation_context = context;
  operation_context.has_url = true;
  operation_context.url = url;
  operation_context.origin = origin;

  if (extension->permissions_data()->IsRestrictedUrl(url,
                                                     /*error=*/nullptr)) {
    return MutationReply(/*applied=*/false, /*reload_required=*/false);
  }
  if (!CanUserCustomizeExtensionSiteAccess(operation_context, *extension)) {
    // The UI entry should have been hidden or disabled; resynchronize instead
    // of failing a stale optimistic toggle.
    return MutationReply(/*applied=*/false, /*reload_required=*/false);
  }

  PermissionsManager* permissions_manager = context.permissions_manager;
  if (*is_on) {
    // ExtensionsMenuViewModel::GrantSiteAccess.
    PermissionsManager::UserSiteAccess current_site_access =
        permissions_manager->GetUserSiteAccess(*extension, url);
    SiteInteraction current_site_interaction =
        GetSiteInteraction(operation_context, *extension);
    if (current_site_access !=
            PermissionsManager::UserSiteAccess::kOnClick ||
        current_site_interaction == SiteInteraction::kGranted) {
      return MutationReply(/*applied=*/false, /*reload_required=*/false);
    }

    PermissionsManager::ExtensionSiteAccess site_access =
        permissions_manager->GetSiteAccess(*extension, url);
    const bool restore_broad_access =
        site_access.withheld_all_sites_access &&
        permissions_manager->HasPreviousBroadSiteAccess(extension->id());
    if (restore_broad_access || site_access.withheld_site_access) {
      PermissionsManager::UserSiteAccess new_site_access =
          restore_broad_access
              ? PermissionsManager::UserSiteAccess::kOnAllSites
              : PermissionsManager::UserSiteAccess::kOnSite;
      bool reload_required = false;
      if (!ApplyUpdateSiteAccess(operation_context, menu_state, *extension,
                                 url, origin, new_site_access, &reload_required,
                                 &error)) {
        return ErrorJson("FAILED_PRECONDITION", error);
      }
      return MutationReply(/*applied=*/true, reload_required);
    }

    // Otherwise the user grants one-time activeTab access. That grant lives on
    // a WebContents (ExtensionActionRunner) that the runtime does not own, so
    // there is no honest way to materialize it here.
    return ErrorJson(
        "UNSUPPORTED",
        "one-time activeTab access needs a host tab; the runtime cannot grant "
        "it without one");
  }

  // ExtensionsMenuViewModel::RevokeSiteAccess.
  PermissionsManager::ExtensionSiteAccess site_access =
      permissions_manager->GetSiteAccess(*extension, url);
  if (site_access.has_site_access || site_access.has_all_sites_access) {
    bool reload_required = false;
    if (!ApplyUpdateSiteAccess(
            operation_context, menu_state, *extension, url, origin,
            PermissionsManager::UserSiteAccess::kOnClick, &reload_required,
            &error)) {
      return ErrorJson("FAILED_PRECONDITION", error);
    }
    return MutationReply(/*applied=*/true, reload_required);
  }
  // The tab-scoped activeTab grant that upstream would clear does not exist.
  return MutationReply(/*applied=*/false, /*reload_required=*/false);
}

std::string HandleSiteAccess(const MenuContext& context,
                             ExtensionsMenuState* menu_state,
                             const base::DictValue& request) {
  const std::string* id = request.FindString("id");
  const std::optional<int> site_access = request.FindInt("site_access");
  if (!id || id->empty() || !site_access.has_value()) {
    return ErrorJson("INVALID_ARGUMENT", "site_access needs id and site_access");
  }
  if (*site_access < 0 || *site_access > 2) {
    return ErrorJson("INVALID_ARGUMENT", "unknown site access value");
  }
  const Extension* extension = FindEnabledExtension(context, *id);
  if (!extension) {
    return ErrorJson("NOT_FOUND", "no enabled extension has id " + *id);
  }

  url::Origin origin;
  GURL url;
  std::string error;
  if (!ResolveOriginAndUrl(request, &origin, &url, &error)) {
    return ErrorJson("INVALID_ARGUMENT", error);
  }

  MenuContext operation_context = context;
  operation_context.has_url = true;
  operation_context.url = url;
  operation_context.origin = origin;

  if (extension->permissions_data()->IsRestrictedUrl(url,
                                                     /*error=*/nullptr)) {
    return MutationReply(/*applied=*/false, /*reload_required=*/false);
  }

  bool reload_required = false;
  if (!ApplyUpdateSiteAccess(
          operation_context, menu_state, *extension, url, origin,
          static_cast<PermissionsManager::UserSiteAccess>(*site_access),
          &reload_required, &error)) {
    return ErrorJson("FAILED_PRECONDITION", error);
  }
  return MutationReply(/*applied=*/true, reload_required);
}

std::string HandleSiteSetting(const MenuContext& context,
                              ExtensionsMenuState* menu_state,
                              const base::DictValue& request) {
  const std::optional<bool> allow = request.FindBool("allow");
  if (!allow.has_value()) {
    return ErrorJson("INVALID_ARGUMENT", "site_setting needs allow");
  }
  url::Origin origin;
  GURL url;
  std::string error;
  if (!ResolveOriginAndUrl(request, &origin, &url, &error)) {
    return ErrorJson("INVALID_ARGUMENT", error);
  }

  PermissionsManager::UserSiteSetting site_setting =
      *allow ? PermissionsManager::UserSiteSetting::kCustomizeByExtension
             : PermissionsManager::UserSiteSetting::kBlockAllExtensions;

  MenuContext operation_context = context;
  operation_context.has_url = true;
  operation_context.url = url;
  operation_context.origin = origin;

  // TabHelper::SetReloadRequired: blocking requires a reload only if an
  // extension currently has granted access; customizing always requires one.
  bool reload_required = false;
  if (site_setting ==
      PermissionsManager::UserSiteSetting::kCustomizeByExtension) {
    reload_required = true;
  } else {
    for (const scoped_refptr<const Extension>& extension :
         context.registry->enabled_extensions()) {
      if (GetSiteInteraction(operation_context, *extension) ==
          SiteInteraction::kGranted) {
        reload_required = true;
        break;
      }
    }
  }
  menu_state->SetReloadRequired(origin, reload_required);

  context.permissions_manager->UpdateUserSiteSetting(origin, site_setting);
  return MutationReply(/*applied=*/true, reload_required);
}

std::string HandleShowRequests(const MenuContext& context,
                               const base::DictValue& request) {
  const std::string* id = request.FindString("id");
  const std::optional<bool> show = request.FindBool("show");
  if (!id || id->empty() || !show.has_value()) {
    return ErrorJson("INVALID_ARGUMENT", "show_requests needs id and show");
  }
  if (!FindInstalledExtension(context, *id)) {
    return ErrorJson("NOT_FOUND", "no installed extension has id " + *id);
  }
  SitePermissionsHelper permissions_helper(context.browser_context);
  permissions_helper.SetShowAccessRequestsInToolbar(*id, *show);
  return MutationReply(/*applied=*/true, /*reload_required=*/false);
}

std::string HandlePin(const MenuContext& context,
                      const base::DictValue& request) {
  const std::string* id = request.FindString("id");
  const std::optional<bool> pinned = request.FindBool("pinned");
  if (!id || id->empty() || !pinned.has_value()) {
    return ErrorJson("INVALID_ARGUMENT", "pin needs id and pinned");
  }
  const Extension* extension = FindInstalledExtension(context, *id);
  if (!extension) {
    return ErrorJson("NOT_FOUND", "no installed extension has id " + *id);
  }
  if (!context.action_manager->GetExtensionAction(*extension)) {
    return ErrorJson("FAILED_PRECONDITION",
                     "extension " + *id + " has no manifest action");
  }

  extensions::ExtensionIdList pinned_extensions =
      context.prefs->GetPinnedExtensions();
  bool is_pinned =
      std::find(pinned_extensions.begin(), pinned_extensions.end(), *id) !=
      pinned_extensions.end();
  if (is_pinned != *pinned) {
    if (*pinned) {
      pinned_extensions.push_back(*id);
    } else {
      pinned_extensions.erase(
          std::remove(pinned_extensions.begin(), pinned_extensions.end(), *id),
          pinned_extensions.end());
    }
    context.prefs->SetPinnedExtensions(pinned_extensions);
  }
  return MutationReply(/*applied=*/true, /*reload_required=*/false);
}

std::string HandleReload(const base::DictValue& request,
                         ExtensionsMenuState* menu_state) {
  const std::string* origin_string = request.FindString("origin");
  if (!origin_string || origin_string->empty()) {
    return ErrorJson("INVALID_ARGUMENT", "reload needs a non-empty origin");
  }
  url::Origin origin = url::Origin::Create(GURL(*origin_string));
  if (origin.opaque() || !origin.GetURL().is_valid()) {
    return ErrorJson("INVALID_ARGUMENT", "origin is not a valid tuple origin");
  }
  menu_state->ClearReloadRequired(origin);
  return MutationReply(/*applied=*/true, /*reload_required=*/false);
}

}  // namespace

ExtensionsMenuState::ExtensionsMenuState() = default;
ExtensionsMenuState::~ExtensionsMenuState() = default;

void ExtensionsMenuState::SetReloadRequired(const url::Origin& origin,
                                            bool reload_required) {
  if (origin.opaque()) {
    return;
  }
  if (reload_required) {
    reload_required_origins_.insert(origin.Serialize());
  } else {
    reload_required_origins_.erase(origin.Serialize());
  }
}

void ExtensionsMenuState::MarkReloadRequired(const url::Origin& origin) {
  SetReloadRequired(origin, true);
}

bool ExtensionsMenuState::IsReloadRequired(const url::Origin& origin) const {
  if (origin.opaque()) {
    return false;
  }
  return reload_required_origins_.contains(origin.Serialize());
}

void ExtensionsMenuState::ClearReloadRequired(const url::Origin& origin) {
  if (origin.opaque()) {
    return;
  }
  reload_required_origins_.erase(origin.Serialize());
}

void ExtensionsMenuState::Clear() {
  reload_required_origins_.clear();
}

std::string HandleExtensionsMenuRequest(content::BrowserContext* context,
                                        ExtensionsMenuState* menu_state,
                                        const std::string& request) {
  DCHECK_CURRENTLY_ON(content::BrowserThread::UI);
  if (!context) {
    return ErrorJson("NOT_AVAILABLE", "extension runtime is not started");
  }
  std::string parse_error;
  std::optional<base::DictValue> parsed =
      ParseRequest(request, &parse_error);
  if (!parsed) {
    return ErrorJson("INVALID_ARGUMENT", "extensions menu " + parse_error);
  }
  const base::DictValue& request_dict = *parsed;
  const std::string* op = request_dict.FindString("op");
  if (!op) {
    return ErrorJson("INVALID_ARGUMENT",
                     "extensions menu request needs op");
  }

  ExtensionsMenuState empty_state;
  if (!menu_state) {
    menu_state = &empty_state;
  }

  MenuContext menu_context;
  std::string error;
  const std::string* url = request_dict.FindString("url");
  if (!BuildMenuContext(context, url ? *url : std::string(), &menu_context,
                        &error)) {
    return ErrorJson("NOT_AVAILABLE", error);
  }

  if (*op == "state") {
    return HandleState(menu_context, menu_state);
  }
  if (*op == "toggle") {
    return HandleToggle(menu_context, menu_state, request_dict);
  }
  if (*op == "site_access") {
    return HandleSiteAccess(menu_context, menu_state, request_dict);
  }
  if (*op == "site_setting") {
    return HandleSiteSetting(menu_context, menu_state, request_dict);
  }
  if (*op == "show_requests") {
    return HandleShowRequests(menu_context, request_dict);
  }
  if (*op == "pin") {
    return HandlePin(menu_context, request_dict);
  }
  if (*op == "reload") {
    return HandleReload(request_dict, menu_state);
  }
  return ErrorJson("INVALID_ARGUMENT", "unknown extensions menu op: " + *op);
}

}  // namespace chromorph
