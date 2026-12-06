// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Acceptance fixture content script.
//
// It intentionally does nothing to the page: the property under test is that
// the engine can install an unpacked extension and that the host registry then
// contains its id. A script that touched the page would make an acceptance run
// harder to interpret (did the install work, or did the script fail to run?).
console.debug("CEM acceptance fixture loaded");
