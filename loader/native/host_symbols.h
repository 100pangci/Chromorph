// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Host symbol probing.
//
// Chrome ships with LTO, --gc-sections and a version script, so most internal
// symbols are absent. This module resolves only symbols that upstream
// guarantees across a given Chromium milestone, and reports what it found.
//
// Resolution strategy (in order):
//   1. dlsym(RTLD_DEFAULT, name) — works for exported symbols.
//   2. dlsym(handle_of_libchrome, name) — works when the symbol is exported by
//      a specific library that is not in the global namespace.
//   3. C++ ABI variants — iterate the common manglings of the same function so
//      a signature change shows up as "missing variant" rather than a crash.
//
// There is deliberately no step 4. Scanning the ELF symbol table and calling an
// address that was not resolved by the dynamic linker is forbidden.

#ifndef CEM_LOADER_HOST_SYMBOLS_H_
#define CEM_LOADER_HOST_SYMBOLS_H_

#include <cstddef>
#include <string>
#include <vector>

namespace cem_loader {

struct SymbolProbe {
  std::string logical_name;   // stable name used in reports
  std::vector<std::string> candidates;  // mangled variants tried in order
  void* address = nullptr;    // nullptr = unresolved
  std::string resolved_name;
  std::string source;         // "RTLD_DEFAULT" | "libchrome" | "libmonochrome"
};

struct SymbolTable {
  std::vector<SymbolProbe> probes;
  // Look up by logical name; nullptr when the logical name is unknown.
  SymbolProbe* Find(const std::string& logical_name);
  const SymbolProbe* Find(const std::string& logical_name) const;
  bool Resolve(const std::string& logical_name, void** out) const;
  size_t ResolvedCount() const;
};

// Builds the probe list for the pinned Chromium milestone. The set is small on
// purpose: every additional symbol is a compatibility liability.
SymbolTable BuildSymbolTable(const std::string& chromium_tag);

// Attempts resolution for every probe. Safe to call more than once.
void ResolveAll(SymbolTable* table);

// Records the loaded library handles used for diagnostics.
struct HostLibraries {
  void* libchrome = nullptr;
  void* libmonochrome = nullptr;
  std::vector<std::string> loaded_names;
};
HostLibraries& Libraries();

// Opens host libraries by well-known name, if present in the process.
void OpenHostLibraries();

}  // namespace cem_loader

#endif  // CEM_LOADER_HOST_SYMBOLS_H_
