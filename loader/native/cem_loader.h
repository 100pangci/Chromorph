// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// CEM loader public interface (JNI-facing).
//
// The loader is the only CEM component that talks to both sides:
//   * downward: dlopen/dlsym into the host Chrome process
//   * upward:   dlopen into libcem_engine.so
//
// It never assumes binary compatibility. Every host interaction is either
// (a) a documented public symbol resolved by name, or (b) a Java-level call
// made through reflection with existence checks. Anything else is recorded as
// a capability gap.

#ifndef CEM_LOADER_H_
#define CEM_LOADER_H_

#include <jni.h>

#include <cstdint>
#include <string>
#include <vector>

// The Chromium milestone this loader was compiled for. GN sets this from
// `cem_expected_chromium_tag` (see loader/native/BUILD.gn). The fallback keeps
// the header self-contained for static analysis and for unit harnesses that
// compile the loader outside GN; a mismatched value would make the loader
// refuse every host, which fails safe rather than grafting the wrong engine.
#ifndef CEM_EXPECTED_CHROMIUM_TAG
#define CEM_EXPECTED_CHROMIUM_TAG "159.0.8154.58"
#endif

namespace cem_loader {

// Result codes mirror cem_status but are loader-local: the loader must be able
// to report failure even when the engine library is absent or unusable.
enum class LoaderStatus : int32_t {
  kOk = 0,
  kNotInitialized = 1,
  kHostUnsupported = 2,
  kEngineMissing = 3,
  kEngineAbiMismatch = 4,
  kEngineInitFailed = 5,
  kSymbolMissing = 6,
  kInternalError = 7,
};

struct HostFingerprint {
  std::string package_name;
  std::string version_name;
  int64_t version_code = 0;
  std::string primary_abi;
  std::string build_fingerprint;
  // Chromium tag reported by the host's own version (e.g. parsed from
  // version_name). Initialize compares this against engine_expected_tag.
  std::string chromium_tag;
  std::string engine_expected_tag;  // from upstream.lock, injected at build
};

struct CapabilityRecord {
  std::string name;
  bool present = false;
  // True when the engine cannot function at all without this capability.
  // A probe that misses a required capability is not a success.
  bool required = false;
  std::string detail;
};

struct LoadReport {
  LoaderStatus status = LoaderStatus::kNotInitialized;
  std::string message;
  HostFingerprint host;
  std::vector<CapabilityRecord> capabilities;
  std::string engine_build_id;
  uint32_t engine_abi = 0;
};

// Entry points. All are safe to call from JNI bindings.
LoadReport ProbeHost(const std::string& package_name,
                     const std::string& version_name,
                     int64_t version_code);

bool Initialize(const HostFingerprint& host,
                const std::string& engine_path,
                const std::string& data_dir,
                const std::string& resource_dir,
                LoadReport* report);

bool IsInitialized();
void Shutdown();

// Returns a snapshot by value; callers may run concurrently with ProbeHost and
// Initialize, so a reference would dangle outside the internal lock.
LoadReport LastReport();

// Installs an unpacked extension by path through the initialized engine.
//
// `browser_context` is a host-owned BrowserContext*, obtained by the Java layer
// from Profile.getNativeBrowserContextPointer() and passed as an opaque
// jlong -- the C ABI never dereferences it. Returns an empty string on success
// or a human-readable error; never throws.
std::string InstallUnpackedExtension(void* browser_context,
                                     const std::string& extension_path);

// Enumerates installed extension ids for the profile, comma-separated.
//
// Returns the ids (possibly empty) on success, or a string starting with
// "error:" when the engine is unavailable. Used by the device acceptance
// harness to prove the registry sees what install_unpacked registered.
std::string ListExtensions(void* browser_context);

}  // namespace cem_loader

#endif  // CEM_LOADER_H_
