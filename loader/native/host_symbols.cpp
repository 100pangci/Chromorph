// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "loader/native/host_symbols.h"

#include <dlfcn.h>
#include <link.h>

#include <algorithm>
#include <cstring>

namespace cem_loader {
namespace {

// Mangled candidates for the symbols the loader cares about.
//
// These manglings are produced by the Clang ABI on arm64 with the C++17
// (Itanium) ABI Chromium uses. Multiple variants cover signature evolution
// (e.g. const-qualified receivers, added default args, noexcept).
//
// IMPORTANT: a probe failing is normal on official Chrome. The report says so.
//
// Every literal below is verified with `llvm-cxxfilt` from the pinned NDK: if
// the demangler echoes the input unchanged, the length prefix is wrong and
// dlsym can never match it. Do not "fix" a name by eye -- an off-by-one in a
// namespace length silently disables the probe. Regenerate with:
//
//   echo _ZN4base11CommandLine17ForCurrentProcessEv | llvm-cxxfilt
//
// The historical bug this guards against: CommandLine/... used 16 instead of
// 17, BrowserContext used 15 instead of 14, and WebContents carried a
// namespace/name split that no compiler emits.
struct ProbeSpec {
  const char* logical;
  // nullptr-terminated so the generated table can hold a variable number of
  // candidates per logical symbol without padding every entry to the largest.
  const char* candidates[8];
};

// The probe table is generated from engine/exports/HostSymbols.json. Do not
// hand-maintain it here: a hand-written table and the JSON contract drifted
// apart once (the contract listed symbols the loader never probed), and that
// drift is invisible until an engine reads a capability that was reported
// present but was never resolved. gen_host_symbols.py --check runs in the test
// suite, and verify_mangling.py validates every literal against llvm-cxxfilt.
constexpr ProbeSpec kProbes[] = {
// Generated lines are PROBE("logical", {"_Z...", "_Z..."}). The candidate
// list contains commas, so PROBE must be variadic; the braces around the
// {__VA_ARGS__} below are the array initializer.
#define PROBE(logical, ...) {logical, {__VA_ARGS__}},
#include "loader/native/host_symbols.inc"
#undef PROBE
};

void* ResolveFrom(const std::string& name, const HostLibraries& libs,
                  std::string* source) {
  void* address = dlsym(RTLD_DEFAULT, name.c_str());
  if (address) {
    *source = "RTLD_DEFAULT";
    return address;
  }
  if (libs.libchrome) {
    address = dlsym(libs.libchrome, name.c_str());
    if (address) {
      *source = "libchrome";
      return address;
    }
  }
  if (libs.libmonochrome) {
    address = dlsym(libs.libmonochrome, name.c_str());
    if (address) {
      *source = "libmonochrome";
      return address;
    }
  }
  return nullptr;
}

}  // namespace

SymbolProbe* SymbolTable::Find(const std::string& logical_name) {
  for (auto& probe : probes) {
    if (probe.logical_name == logical_name) {
      return &probe;
    }
  }
  return nullptr;
}

const SymbolProbe* SymbolTable::Find(const std::string& logical_name) const {
  for (const auto& probe : probes) {
    if (probe.logical_name == logical_name) {
      return &probe;
    }
  }
  return nullptr;
}

bool SymbolTable::Resolve(const std::string& logical_name, void** out) const {
  const auto* probe = Find(logical_name);
  if (!probe || !probe->address) {
    return false;
  }
  *out = probe->address;
  return true;
}

size_t SymbolTable::ResolvedCount() const {
  return std::count_if(probes.begin(), probes.end(),
                       [](const SymbolProbe& p) { return p.address != nullptr; });
}

SymbolTable BuildSymbolTable(const std::string& chromium_tag) {
  // The tag is accepted so callers cannot forget which milestone the table was
  // authored against; the probe list itself is fixed at build time.
  (void)chromium_tag;
  SymbolTable table;
  for (const auto& spec : kProbes) {
    SymbolProbe probe;
    probe.logical_name = spec.logical;
    for (const char* candidate : spec.candidates) {
      if (candidate) {
        probe.candidates.emplace_back(candidate);
      }
    }
    table.probes.push_back(std::move(probe));
  }
  return table;
}

void ResolveAll(SymbolTable* table) {
  auto& libs = Libraries();
  for (auto& probe : table->probes) {
    if (probe.address) {
      continue;
    }
    for (const auto& candidate : probe.candidates) {
      std::string source;
      void* address = ResolveFrom(candidate, libs, &source);
      if (address) {
        probe.address = address;
        probe.resolved_name = candidate;
        probe.source = source;
        break;
      }
    }
  }
}

HostLibraries& Libraries() {
  static HostLibraries libs;
  return libs;
}

void OpenHostLibraries() {
  auto& libs = Libraries();
  if (!libs.libchrome) {
    libs.libchrome = dlopen("libchrome.so", RTLD_NOW | RTLD_NOLOAD);
    if (libs.libchrome) {
      libs.loaded_names.emplace_back("libchrome.so");
    }
  }
  if (!libs.libmonochrome) {
    libs.libmonochrome = dlopen("libmonochrome.so", RTLD_NOW | RTLD_NOLOAD);
    if (libs.libmonochrome) {
      libs.loaded_names.emplace_back("libmonochrome.so");
    }
  }
}

}  // namespace cem_loader
