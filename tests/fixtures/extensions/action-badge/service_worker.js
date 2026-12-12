// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// The toolbar reads this state through the runtime's real ExtensionAction.
const BADGE_TEXT = "G6";
const BADGE_BACKGROUND = "#0B57D0";

chrome.action.setBadgeBackgroundColor({color: BADGE_BACKGROUND});
chrome.action.setBadgeText({text: BADGE_TEXT});

chrome.action.onClicked.addListener((tab) => {
  chrome.storage.local.get(["g6_action_clicks"], (values) => {
    const clicks = (values.g6_action_clicks || 0) + 1;
    chrome.storage.local.set({
      g6_action_clicks: clicks,
      g6_action_last_tab: tab && typeof tab.id === "number" ? tab.id : -1
    });
    // Change the badge after the click so the host can prove it refreshed a
    // live ExtensionAction rather than a cached copy.
    chrome.action.setBadgeText({text: BADGE_TEXT + "+"});
  });
});
