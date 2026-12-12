# Copyright 2025 The Chromorph Authors
# Use of this source code is governed by a BSD-style license that can be
# found in the LICENSE file.
#
# Chromorph keeps Chromium sources unmodified. Instead of adding an entry to
# //tools/gritsettings/resource_ids.spec, the extension runtime grit target
# points at this middle-layer file through grit()'s "resource_ids" argument.
# The first id is above every id assigned by the upstream spec (max 12799), so
# the resulting pak can be merged with upstream paks without collisions.
{
  # Relative from this file to the Chromium checkout root.
  "SRCDIR": "../../../..",

  "engine/extension_apk/resources/extensions_ui/extensions_ui_resources.grd": {
    "includes": [20000],
  },
}
