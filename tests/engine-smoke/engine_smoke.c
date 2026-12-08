/* Engine smoke harness: exercises the published C ABI on a real device.
 *
 * Compiled as C++ by the build script (the NDK C++ toolchain is the only one
 * the project already depends on), so the JNI entry points use the C++
 * JNIEnv form.
 *
 * It answers one question with evidence rather than inference: does this
 * engine artifact load, initialise, and fail closed on a real Android
 * process? It is NOT a Chromium host -- no Profile, no BrowserThread, no
 * ExtensionsBrowserClient -- so CEM_OK from cem_engine_init means the CEM
 * wrapper initialised, not that the Chromium extension runtime started.
 *
 * Every check is an assertion, not a print. The Java side turns the returned
 * summary into a process exit code, so a regression (missing export, wrong
 * status, capability reported present while unbound) fails the run instead of
 * producing a log that merely looks plausible.
 *
 * The expected export list is generated from engine/exports/cem_engine.map by
 * tests/engine-smoke/build_smoke_apk.py. It used to be a hand-copied array,
 * which kept reporting 25/25 after the map changed.
 *
 * Native-library and files directory paths arrive from the Java side, taken
 * from the running process. The previous version hardcoded
 * /data/user/0/dev.cem.smoke/lib/, which is not nativeLibraryDir on modern
 * Android; the copy failed and the W^X check silently degraded to a skip.
 */
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#include "cem_smoke_exports.h"

/* This harness is the one file built with the bare NDK clang++ driver rather
 * than through a Chromium GN target, so it does not inherit the sysroot that
 * makes <android/log.h> visible. Declaring the one liblog entry point it uses
 * keeps the harness buildable with nothing but the NDK (the same reason
 * loader/native avoids base/android headers). The ABI is stable: int
 * __android_log_print(int prio, const char* tag, const char* fmt, ...). */
extern "C" int __android_log_print(int, const char*, const char*, ...);
#define ANDROID_LOG_INFO 4
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "CEM-SMOKE", __VA_ARGS__)

typedef uint32_t (*abi_fn)(void);
typedef const char* (*bid_fn)(void);
typedef int (*status_fn)(void);
typedef int (*init_fn)(const void*);
typedef int (*probe_fn)(const char*);
typedef int (*bind_fn)(const void*);
typedef int (*profile_fn)(void*, int, uint64_t*);
typedef const char* (*err_fn)(void);
typedef int (*state_fn)(int*);
typedef const char* (*state_name_fn)(int);

/* Status codes from engine/exports/cem_engine_api.h. */
enum {
  CEM_OK_ = 0,
  CEM_ERR_INVALID_ARGUMENT_ = 1,
  CEM_ERR_NOT_INITIALIZED_ = 2,
  CEM_ERR_ALREADY_INITIALIZED_ = 3,
  CEM_ERR_UNSUPPORTED_ = 5,
};

/* cem_engine_state ladder from the same header. */
enum {
  CEM_STATE_LIBRARY_LOADED_ = 0,
  CEM_STATE_ABI_VERIFIED_ = 1,
  CEM_STATE_CEM_INITIALIZED_ = 2,
  CEM_STATE_CHROMIUM_RUNTIME_INITIALIZED_ = 3,
  CEM_STATE_EXTENSION_SYSTEM_READY_ = 4,
  CEM_STATE_EXTENSION_REGISTERED_ = 5,
  CEM_STATE_EXTENSION_RUNNING_ = 6,
};

static int g_failures;
static int g_checks;

/* Definitions so the shim can pass real callbacks before clearing them. Plain
 * static functions, not lambdas: they cross the C ABI as function pointers. */
static void* smoke_alloc(size_t n) { return malloc(n); }
static void smoke_free(void* p) { free(p); }

/* Records a failed assertion and keeps going, so one log shows every problem
 * rather than only the first. */
static void check(int ok, const char* what) {
  ++g_checks;
  if (!ok) {
    ++g_failures;
    LOG("FAIL %s", what);
  } else {
    LOG("ok   %s", what);
  }
}

/* Copies a file and reports whether the bytes arrived intact. Returns 0 on
 * success; on failure fills err with the reason. */
static int copy_file(const char* src, const char* dst, char* err, size_t errlen) {
  FILE* in = fopen(src, "rb");
  if (!in) {
    snprintf(err, errlen, "open %s: %s", src, strerror(errno));
    return -1;
  }
  FILE* out = fopen(dst, "wb");
  if (!out) {
    snprintf(err, errlen, "create %s: %s", dst, strerror(errno));
    fclose(in);
    return -1;
  }
  char buf[256 * 1024];
  size_t n;
  int rc = 0;
  while ((n = fread(buf, 1, sizeof(buf), in)) > 0) {
    if (fwrite(buf, 1, n, out) != n) {
      snprintf(err, errlen, "write %s: %s", dst, strerror(errno));
      rc = -1;
      break;
    }
  }
  if (rc == 0 && ferror(in)) {
    snprintf(err, errlen, "read %s: %s", src, strerror(errno));
    rc = -1;
  }
  if (fclose(out) != 0 && rc == 0) {
    snprintf(err, errlen, "close %s: %s", dst, strerror(errno));
    rc = -1;
  }
  fclose(in);
  return rc;
}

/* Runs every assertion and returns the number of failures. */
static int run_checks(const char* native_lib_dir, const char* files_dir) {
  char what[256];

  void* h = dlopen("libcem_engine.so", RTLD_NOW | RTLD_LOCAL);
  if (!h) {
    LOG("dlopen failed: %s", dlerror());
    ++g_checks;
    ++g_failures;
    return g_failures;
  }
  LOG("dlopen ok");

  int missing = 0;
  for (size_t i = 0; i < kSmokeExportCount; ++i) {
    if (!dlsym(h, kSmokeExports[i])) {
      ++missing;
      LOG("MISSING %s", kSmokeExports[i]);
    }
  }
  snprintf(what, sizeof(what), "exports %d/%d present (map-generated list)",
           (int)(kSmokeExportCount - missing), (int)kSmokeExportCount);
  check(missing == 0, what);

  abi_fn abi = (abi_fn)dlsym(h, "cem_engine_abi_version");
  bid_fn bid = (bid_fn)dlsym(h, "cem_engine_build_id");
  bind_fn bind = (bind_fn)dlsym(h, "cem_host_bind_at_runtime");
  probe_fn probe = (probe_fn)dlsym(h, "cem_host_probe");
  init_fn init = (init_fn)dlsym(h, "cem_engine_init");
  status_fn shutdown = (status_fn)dlsym(h, "cem_engine_shutdown");
  profile_fn profile = (profile_fn)dlsym(h, "cem_profile_create");
  err_fn last_error = (err_fn)dlsym(h, "cem_host_last_error");
  state_fn get_state = (state_fn)dlsym(h, "cem_engine_get_state");
  state_name_fn state_name = (state_name_fn)dlsym(h, "cem_engine_state_name");

  check(abi && bid && bind && probe && init && shutdown && profile && last_error
                && get_state && state_name,
        "every symbol this harness calls resolved");

  if (!abi || !get_state || !state_name) {
    dlclose(h);
    return g_failures;
  }

  /* Ladder before init: the symbol is reachable, so LIBRARY_LOADED is the
   * only rung that may be reported. A higher value here means the engine
   * claims state it has not observed. */
  {
    int s = -1;
    int rc = get_state(&s);
    snprintf(what, sizeof(what), "state_before_init=%d/%s (expect 0)",
             s, s >= 0 ? state_name(s) : "?");
    check(rc == CEM_OK_ && s == CEM_STATE_LIBRARY_LOADED_, what);
    int bogus = -1;
    int rc_bad = get_state(NULL);
    snprintf(what, sizeof(what), "get_state(NULL)=%d (expect 1)", rc_bad);
    check(rc_bad == CEM_ERR_INVALID_ARGUMENT_, what);
    (void)bogus;
  }

  unsigned v = abi();
  snprintf(what, sizeof(what), "abi=%u (header says 1)", v);
  check(v == 1, what);

  const char* build_id = bid ? bid() : nullptr;
  snprintf(what, sizeof(what), "build_id present: %s",
           build_id ? build_id : "(null)");
  check(build_id != nullptr && build_id[0] != 0
                && strcmp(build_id, "unversioned") != 0,
        what);

  /* Install a real binding first, then clear it. Without the first step the
   * old harness "proved" that NULL clears previous bindings by calling NULL on
   * a fresh process, which cannot distinguish clearing from never having had
   * any. */
  if (bind && probe) {
    struct {
      void* (*alloc)(size_t);
      void (*free)(void*);
      int (*post_task)(int, void (*)(void*), void*);
      int (*feature_enabled)(const char*);
      uint64_t reserved[8];
    } bound;
    memset(&bound, 0, sizeof(bound));
    bound.alloc = smoke_alloc;
    bound.free = smoke_free;
    int rc = bind(&bound);
    snprintf(what, sizeof(what), "bind(non-null)=%d", rc);
    check(rc == CEM_OK_, what);
    int a = probe("alloc");
    int f = probe("free");
    snprintf(what, sizeof(what), "probe after bind: alloc=%d free=%d (expect 0)",
             a, f);
    check(a == CEM_OK_ && f == CEM_OK_, what);
    int p = probe("post_task");
    snprintf(what, sizeof(what),
             "probe(post_task)=%d after bind (expect 5: still null)", p);
    check(p == CEM_ERR_UNSUPPORTED_, what);

    /* Now clear them and confirm the probe stops claiming them. */
    rc = bind(NULL);
    snprintf(what, sizeof(what), "bind(NULL)=%d", rc);
    check(rc == CEM_OK_, what);
    a = probe("alloc");
    snprintf(what, sizeof(what),
             "probe(alloc)=%d after bind(NULL) (expect 5: cleared)", a);
    check(a == CEM_ERR_UNSUPPORTED_, what);

    int bogus = probe("bogus_capability");
    snprintf(what, sizeof(what),
             "probe(bogus)=%d (expect 1: unknown, not silently ok)", bogus);
    check(bogus == CEM_ERR_INVALID_ARGUMENT_, what);
    const char* err = last_error ? last_error() : nullptr;
    snprintf(what, sizeof(what), "last_error names the unknown capability: %s",
             err ? err : "(null)");
    check(err != nullptr && strstr(err, "bogus_capability") != nullptr, what);
  }

  if (init && shutdown) {
    struct {
      uint32_t abi_version;
      const char* host_package;
      const char* host_version;
      const char* data_dir;
      const char* resource_dir;
      uint64_t reserved[4];
    } cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.abi_version = 1;
    cfg.host_package = "dev.cem.smoke";
    cfg.host_version = "159.0.8154.58";
    cfg.data_dir = files_dir;
    cfg.resource_dir = files_dir;
    int rc = init(&cfg);
    snprintf(what, sizeof(what),
             "engine_init=%d (CEM wrapper only; no Chromium runtime)", rc);
    check(rc == CEM_OK_, what);
    if (rc == CEM_OK_) {
      /* After init the ladder must stop at CEM_INITIALIZED: this process has
       * no Chromium profile, so nothing may claim the extension system is
       * ready. That is the whole point of the ladder. */
      int s = -1;
      get_state(&s);
      snprintf(what, sizeof(what),
               "state_after_init=%d/%s (expect 2: exactly cem_initialized)",
               s, s >= 0 ? state_name(s) : "?");
      check(s == CEM_STATE_CEM_INITIALIZED_, what);

      int rc2 = init(&cfg);
      snprintf(what, sizeof(what), "engine_init(second)=%d (expect 3)", rc2);
      check(rc2 == CEM_ERR_ALREADY_INITIALIZED_, what);
    }
    if (profile) {
      uint64_t handle = 0;
      int rc3 = profile(NULL, 0, &handle);
      snprintf(what, sizeof(what), "profile_create(NULL)=%d (expect 1)", rc3);
      check(rc3 == CEM_ERR_INVALID_ARGUMENT_, what);
    }
    int rc4 = shutdown();
    snprintf(what, sizeof(what), "engine_shutdown=%d", rc4);
    check(rc4 == CEM_OK_, what);
    /* After shutdown the ladder must fall back to LIBRARY_LOADED, never stay
     * at a rung that is no longer true. */
    {
      int s = -1;
      get_state(&s);
      snprintf(what, sizeof(what),
               "state_after_shutdown=%d/%s (expect 0: reset)", s,
               s >= 0 ? state_name(s) : "?");
      check(s == CEM_STATE_LIBRARY_LOADED_, what);
    }
    /* Shutdown is documented idempotent. */
    int rc5 = shutdown();
    snprintf(what, sizeof(what), "engine_shutdown(second)=%d (expect 0)", rc5);
    check(rc5 == CEM_OK_, what);
  }
  dlclose(h);

  /* W^X: copy the engine out of the APK's native lib dir into filesDir and
   * dlopen it from there. NativeLoader.extractEngine() stages the engine in
   * filesDir, so this decides whether that design can work at targetSdk 36.
   * NativeLoader uses the same extract-then-dlopen ordering, so a failure
   * here is a failure of the product design, not just of this harness. */
  {
    char src[1024];
    char dst[1024];
    snprintf(src, sizeof(src), "%s/libcem_engine.so", native_lib_dir);
    snprintf(dst, sizeof(dst), "%s/libcem_engine.so", files_dir);
    char err[512];
    if (copy_file(src, dst, err, sizeof(err)) != 0) {
      /* Not a skip: the source .so must be in nativeLibraryDir, because the
       * packaging step stores it uncompressed and extractNativeLibs is true.
       * A missing source means the APK is wrong, which is exactly what a
       * smoke test should catch. */
      snprintf(what, sizeof(what), "filesdir_dlopen source copy failed: %s", err);
      check(0, what);
    } else {
      void* hfiles = dlopen(dst, RTLD_NOW | RTLD_LOCAL);
      snprintf(what, sizeof(what),
               "filesdir_dlopen=%s (targetSdk 36 W^X: filesDir is executable)",
               hfiles ? "ok" : dlerror());
      check(hfiles != nullptr, what);
      if (hfiles) {
        dlclose(hfiles);
      }
      remove(dst);
    }
  }

  return g_failures;
}

/* extern "C" is load-bearing: this file is compiled as C++, and without it the
 * JNI entry point is C++-mangled to
 * _Z38Java_dev_cem_smoke_EngineSmoke_probeP7_JNIEnvP7_jclass...
 * System.loadLibrary succeeds but the first native call fails with
 * "No implementation found for ... probe(java.lang.String, java.lang.String)".
 * Measured on the device before this was added. */
extern "C" JNIEXPORT jstring JNICALL
Java_dev_cem_smoke_EngineSmoke_probe(JNIEnv* env, jclass cls,
                                     jstring native_lib_dir,
                                     jstring files_dir) {
  const char* lib = env->GetStringUTFChars(native_lib_dir, nullptr);
  const char* files = env->GetStringUTFChars(files_dir, nullptr);
  char report[256];
  int failures;
  if (!lib || !files) {
    failures = 1;
    snprintf(report, sizeof(report), "FAIL: JNI string conversion");
  } else {
    failures = run_checks(lib, files);
    snprintf(report, sizeof(report), "failures=%d checks=%d", failures, g_checks);
  }
  LOG("smoke summary: %s", report);
  if (lib) {
    env->ReleaseStringUTFChars(native_lib_dir, lib);
  }
  if (files) {
    env->ReleaseStringUTFChars(files_dir, files);
  }
  return env->NewStringUTF(failures == 0 ? "PASS" : "FAIL");
}
