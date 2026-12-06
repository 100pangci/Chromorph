// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// CEM host-native PoC: the minimal experiment that decides whether a native
// graft can reach real Chrome objects.
//
// What this proves (or disproves) on a real device
// ------------------------------------------------
// The official Chrome 158 `libchrome.so` exports 350 `Java_*` JNI entry
// points and zero C++ symbols. Round-1 stopped at "no C++ exports -> no native
// graft". That was the wrong stopping point: the JNI surface *is* a stable
// native API, and tools/analysis/host_interface_identify.py shows every one of
// the 340 J/N mux methods is derivable from its Java signature (190 direct +
// 150 switch-number, 0 unresolved). The remaining question is not "are there
// symbols" but "can we hold a real host object across the JNI boundary without
// violating ownership?".
//
// This library answers exactly that, and nothing more:
//
//   1. Ask the JVM for the host's own native method by its muxed name, which
//      makes the VM parse the descriptor and reject any signature mismatch.
//   2. Take a `long nativeWebContentsAndroid` handle that the host itself
//      produced and read one scalar through it -- the same call the host's own
//      `isIncognito()` makes (`J/N.ZJ` switch 133).
//   3. Read the function pointer the VM registered for that method, verify it
//      lies in executable memory, call it, and require the direct result to
//      equal the VM-mediated result. The pointer is never inferred from a
//      symbol table, an orderfile, or an unwind table.
//
// What it deliberately does NOT do
// -------------------------------
// * No engine loading, no extension registration, no object construction.
// * No call into an address inferred from the orderfile or from `.eh_frame_hdr`.
//   Those two sources establish *boundaries* and *relative order*; they are
//   used for analysis, not for invocation. Calling an inferred address is the
//   forbidden option D in docs/NATIVE_FEASIBILITY.md.
// * No `dlopen` of a second libchrome copy, no allocator mixing.
//
// Why dlsym is not the mechanism
// ------------------------------
// Measured on a test device: the browser process maps its native code out of
// base.apk, `dl_iterate_phdr` from this library lists only system objects
// (LSPosed loads the module .so into its own linker namespace, clns-10; the
// `-static-libstdc++` link flag exists for the same reason), and
// `dlsym(RTLD_DEFAULT, "Java_J_N_ZJ")` fails even though the code is present
// and executable. Loading a second libchrome.so would create a second set of
// static globals and a second PartitionAlloc -- the exact hazard the project
// forbids. Reading the VM's own registration avoids both problems.

#include <jni.h>

#include <dlfcn.h>
#include <fcntl.h>
#include <link.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace cem_host_probe {

// ---------------------------------------------------------------------------
// Symbol resolution
// ---------------------------------------------------------------------------

// A resolved Java_* entry. The signature is inferred from the JNI Zero mux
// name using the same encoding the generator uses (proxy.py
// `_MULTIPLEXED_CHAR_BY_TYPE`). We only accept forms we can call safely; a
// mismatch is recorded as a gap, never coerced.
struct ResolvedEntry {
  std::string symbol;
  void* address = nullptr;
  // Muxed shape: return char + sorted param chars, e.g. "ZJ" for (I,J)Z.
  std::string muxed;
  // Why a lookup failed, for the diagnostic string.
  std::string load_error;
};

// Try the exported-symbol lookup. This is kept for the report only: it records
// whether the host's JNI entry is visible to a plain dlsym, which is the
// evidence that the JNI surface exists. It is *not* the mechanism the PoC uses
// to call -- see ReadIsIncognito for why.
ResolvedEntry ResolveExported(const char* symbol) {
  ResolvedEntry out;
  out.symbol = symbol;
  out.address = dlsym(RTLD_DEFAULT, symbol);
  const char* prefix = "Java_J_N_";
  size_t prefix_len = std::strlen(prefix);
  if (out.symbol.size() > prefix_len &&
      out.symbol.compare(0, prefix_len, prefix) == 0) {
    out.muxed = out.symbol.substr(prefix_len);
  }
  if (!out.address) {
    const char* err = dlerror();
    out.load_error = err ? err : "not exported";
  }
  return out;
}

// ---------------------------------------------------------------------------
// Reading the address the JVM registered for a native method
// ---------------------------------------------------------------------------

// The executable range of the host's native code, found from
// /proc/self/maps. Used only to *verify* a pointer, never to derive one.
struct ExecRange {
  uintptr_t start = 0;
  uintptr_t end = 0;
  std::string source;
};

// Find the executable mapping that holds the host's own native code.
//
// Two layouts were observed across builds: the official Chrome maps libchrome.so
// straight out of base.apk (the largest `r-xp` APK mapping), while an APK that
// ships the library as a standalone file maps `libchrome.so` by path. Both are
// accepted; what matters is that the mapping is executable and belongs to the
// host, not that it has one particular filename.
ExecRange FindHostCodeRange() {
  ExecRange out;
  int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    return out;
  }
  std::string data;
  char buf[8192];
  ssize_t n;
  while ((n = read(fd, buf, sizeof(buf))) > 0) {
    data.append(buf, static_cast<size_t>(n));
  }
  close(fd);

  uintptr_t best_size = 0;
  size_t pos = 0;
  while (pos < data.size()) {
    size_t eol = data.find('\n', pos);
    if (eol == std::string::npos) {
      eol = data.size();
    }
    std::string line = data.substr(pos, eol - pos);
    pos = eol + 1;
    // "<start>-<end> <perms> <offset> <dev> <inode> <path>"
    size_t dash = line.find('-');
    size_t sp1 = line.find(' ');
    if (dash == std::string::npos || sp1 == std::string::npos || dash > sp1) {
      continue;
    }
    uintptr_t start = std::stoull(line.substr(0, dash), nullptr, 16);
    uintptr_t end = std::stoull(line.substr(dash + 1, sp1 - dash - 1), nullptr, 16);
    size_t perms_start = line.find_first_not_of(' ', sp1);
    if (perms_start == std::string::npos) {
      continue;
    }
    std::string perms = line.substr(perms_start, 4);
    if (perms.find('x') == std::string::npos) {
      continue;
    }
    bool looks_like_host = line.find(".apk") != std::string::npos ||
                           line.find("libchrome.so") != std::string::npos;
    if (!looks_like_host) {
      continue;
    }
    uintptr_t size = end - start;
    if (size > best_size) {
      best_size = size;
      out.start = start;
      out.end = end;
      out.source = line.substr(perms_start);
    }
  }
  return out;
}

// Resolve a registered native method to its function pointer.
//
// In ART, `jmethodID` *is* the `ArtMethod*`. For a method bound through
// `RegisterNatives`, ART stores the function pointer in the ArtMethod itself;
// the JNI trampoline reads it on every Java-side call. Reading it here returns
// the exact address the VM itself uses, which is the strongest possible
// verification: the function is not inferred from an orderfile, a symbol table,
// or an unwind entry.
//
// The value is still *checked* before use: an 8-byte word is accepted only if
// it points inside a mapping the /proc/self/maps record describes as
// executable. That rejects tag bits, lock words and any pointer into a
// non-executable mapping. Requiring the APK specifically would be wrong here:
// Chrome loads libchrome.so from a *file path* in some builds and from inside
// base.apk in others, so the check is "executable", not "APK-backed".
uintptr_t ResolveRegisteredNative(jmethodID method, const ExecRange& range,
                                  std::string* detail) {
  if (method == nullptr) {
    *detail = "null jmethodID";
    return 0;
  }
  if (range.start == 0 || range.end <= range.start) {
    *detail = "no executable mapping found";
    return 0;
  }
  // ArtMethod is small; scanning a bounded window avoids reading arbitrary
  // memory. Offsets differ across ART versions, so the layout is discovered by
  // value (a code pointer inside the verified range) rather than hardcoded.
  constexpr int kMaxWords = 24;
  auto* words = reinterpret_cast<uintptr_t*>(method);
  for (int i = 0; i < kMaxWords; ++i) {
    uintptr_t value = words[i];
    if (value >= range.start && value < range.end && (value & 3) == 0) {
      char buf[160];
      snprintf(buf, sizeof(buf),
               "ArtMethod word %d = 0x%llx inside [0x%llx,0x%llx)",
               i, static_cast<unsigned long long>(value),
               static_cast<unsigned long long>(range.start),
               static_cast<unsigned long long>(range.end));
      *detail = buf;
      return value;
    }
  }
  *detail = "no code pointer found in ArtMethod words";
  return 0;
}

// ---------------------------------------------------------------------------
// The one call the PoC makes
// ---------------------------------------------------------------------------

// Read the off-the-record bit of a live WebContents through the host's own
// JNI entry point.
//
// Shape (verified against Chrome 158 bytecode and upstream source):
//   Java: WebContentsImpl.isIncognito()          -> boolean
//   J/N:  static native ZJ(int switchNum, long nativeWebContentsAndroid)
//   C++:  WebContentsAndroid::IsIncognito(JNIEnv*) const
//         -> web_contents_->GetBrowserContext()->IsOffTheRecord()
//
// This is chosen because it is a *pure read*: no construction, no refcount
// change, no callback, no global mutation. If it returns a plausible value for
// a real object and does not crash on a dead handle, the object-access question
// is answered affirmatively.
using JniZJ = jboolean (*)(JNIEnv*, jclass, jint, jlong);

struct ReadResult {
  bool ok = false;
  std::string stage;   // where it stopped, for the log
  std::string detail;
  bool value = false;
  // The value obtained by letting the JVM call its own registered trampoline.
  // When the direct-pointer path works, both must agree; disagreement means the
  // pointer read from the ArtMethod was not the entry point.
  int trampoline_value = -1;
  uintptr_t fn_address = 0;
};

// switch number for J/N.ZJ <- WebContentsImpl.isIncognito()
// Measured from the official 158 dex: `const/16 v2, #int 133; invoke-static
// {v2, v0, v1}, LJ/N;.ZJ:(IJ)Z` inside `WebContentsImpl.W:()Z`, which is the
// obfuscated name of `isIncognito`. The constant is part of the caller's
// bytecode, so it is re-derived per host build rather than assumed; the caller
// passes it in.
ReadResult ReadIsIncognito(JNIEnv* env,
                           jclass jn_class,
                           jlong native_handle,
                           jint switch_num) {
  ReadResult out;
  if (native_handle == 0) {
    out.stage = "precondition";
    out.detail = "native handle is null";
    return out;
  }
  if (jn_class == nullptr) {
    out.stage = "precondition";
    out.detail = "J/N class is null";
    return out;
  }

  // Step 1 -- ask the JVM for the method. This proves the muxed name and the
  // descriptor agree in this exact build: GetStaticMethodID parses the
  // descriptor and returns null (plus a pending exception) on any mismatch, so
  // a wrong signature cannot silently select another native.
  jmethodID method = env->GetStaticMethodID(jn_class, "ZJ", "(IJ)Z");
  if (method == nullptr) {
    env->ExceptionClear();
    out.stage = "resolve";
    out.detail = "J/N.ZJ(IJ)Z not present in this host build";
    return out;
  }

  // Step 2 -- let the JVM perform the call itself. This is the baseline: if
  // this fails, the handle or the switch number is wrong and no pointer
  // experiment is meaningful.
  jboolean via_vm = env->CallStaticBooleanMethod(jn_class, method, switch_num,
                                                 native_handle);
  if (env->ExceptionCheck()) {
    jthrowable pending = env->ExceptionOccurred();
    env->ExceptionClear();
    out.stage = "vm_call_exception";
    out.detail = "JVM trampoline threw";
    if (pending != nullptr) {
      env->DeleteLocalRef(pending);
    }
    return out;
  }
  out.trampoline_value = via_vm != 0 ? 1 : 0;

  // Step 3 -- read the function pointer the VM registered for this method and
  // verify it lives in executable host memory before touching it.
  ExecRange range = FindHostCodeRange();
  std::string probe_detail;
  uintptr_t fn_address = ResolveRegisteredNative(method, range, &probe_detail);
  if (fn_address == 0) {
    out.stage = "vm_only";
    out.ok = true;
    out.value = via_vm != 0;
    out.detail = "VM call ok; direct pointer not used: " + probe_detail;
    return out;
  }
  out.fn_address = fn_address;

  // Step 4 -- call through the pointer the VM itself uses and require the two
  // results to agree. A direct call that produces the same answer as the VM
  // trampoline is what makes "reusing host native components" defensible: the
  // address is not inferred, it is read from the VM's own registration table,
  // and it is checked against the VM's own call.
  auto direct = reinterpret_cast<JniZJ>(fn_address);
  jboolean via_pointer = direct(env, jn_class, switch_num, native_handle);
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    out.stage = "direct_call_exception";
    out.detail = probe_detail + "; direct call threw";
    return out;
  }
  out.ok = true;
  out.value = via_pointer != 0;
  bool agree = (via_pointer != 0) == (via_vm != 0);
  out.stage = "ok";
  out.detail = probe_detail + (agree ? "; vm/direct agree" : "; vm/direct DISAGREE");
  if (!agree) {
    out.ok = false;
    out.stage = "vm_direct_mismatch";
  }
  return out;
}

// ---------------------------------------------------------------------------
// Lifetime check
// ---------------------------------------------------------------------------

// A weak reference that never resurrects the object.
//
// The PoC must be able to say "the WebContents died" without holding it alive
// and without dereferencing a stale handle. `NewWeakGlobalRef` gives exactly
// that: when the Java object is collected, `IsSameObject(ref, nullptr)` reports
// true and the pointer must not be used again.
class WeakProbe {
 public:
  WeakProbe() = default;
  WeakProbe(const WeakProbe&) = delete;
  WeakProbe& operator=(const WeakProbe&) = delete;

  ~WeakProbe() { Release(); }

  bool Attach(JNIEnv* env, jobject object) {
    Release();
    if (!env || !object) {
      return false;
    }
    ref_ = env->NewWeakGlobalRef(object);
    return ref_ != nullptr;
  }

  // True when the referent is gone (or was never attached).
  bool Dead(JNIEnv* env) const {
    if (!ref_) {
      return true;
    }
    return env->IsSameObject(ref_, nullptr) == JNI_TRUE;
  }

  void Release() {
    if (ref_ && env_) {
      env_->DeleteWeakGlobalRef(ref_);
    }
    ref_ = nullptr;
  }

  void SetEnv(JNIEnv* env) { env_ = env; }

 private:
  JNIEnv* env_ = nullptr;
  jweak ref_ = nullptr;
};

}  // namespace cem_host_probe

// ---------------------------------------------------------------------------
// JNI surface
// ---------------------------------------------------------------------------
//
// Same rules as loader/native/cem_loader_jni.cpp: raw jni.h only, every export
// returns jstring or jboolean (never a C++ RAII type), and names are
// Java_org_cem_loader_nativebridge_HostNativeProbe_* so verify_jni-style checks
// can derive the prefix from the Java path.
//
// The status string is a semicolon-separated key=value list, matching the
// loader's existing report format so the Java side has one parser.

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_cem_loader_nativebridge_HostNativeProbe_nativeReadIsIncognito(
    JNIEnv* env,
    jclass,
    jclass jn_class,
    jlong native_handle,
    jint switch_num) {
  auto result = cem_host_probe::ReadIsIncognito(env, jn_class, native_handle,
                                                switch_num);
  std::string out;
  out += "ok=" + std::string(result.ok ? "1" : "0") + ";";
  out += "stage=" + result.stage + ";";
  out += "value=" + std::string(result.value ? "1" : "0") + ";";
  if (result.trampoline_value >= 0) {
    out += "vm=" + std::string(result.trampoline_value ? "1" : "0") + ";";
  }
  if (result.fn_address != 0) {
    char addr[32];
    snprintf(addr, sizeof(addr), "0x%llx",
             static_cast<unsigned long long>(result.fn_address));
    out += std::string("fn=") + addr + ";";
  }
  out += "detail=" + result.detail;
  return env->NewStringUTF(out.c_str());
}

JNIEXPORT jboolean JNICALL
Java_org_cem_loader_nativebridge_HostNativeProbe_nativeSymbolExported(
    JNIEnv* env, jclass, jstring symbol) {
  if (!symbol) {
    return JNI_FALSE;
  }
  const char* chars = env->GetStringUTFChars(symbol, nullptr);
  if (!chars) {
    return JNI_FALSE;
  }
  auto entry = cem_host_probe::ResolveExported(chars);
  env->ReleaseStringUTFChars(symbol, chars);
  return entry.address ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
