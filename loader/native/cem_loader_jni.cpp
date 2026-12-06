// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// JNI bindings for the loader.
//
// These are the only native entry points the LSPosed Java module calls. They
// are intentionally coarse: the Java side asks for a probe report, an
// initialize, and a shutdown, and reads structured status back as strings the
// module can log and display.
//
// This file uses raw jni.h only. It deliberately does NOT include
// base/android/{jni_android,jni_string}.h: those pull in the whole Chromium
// base target, which is not available when building the loader standalone and
// which would make libcem_loader.so impossible to ship inside the module APK.
// The loader must be buildable with nothing but the NDK.
//
// Symbol contract: the Java class is org.cem.loader.nativebridge.NativeLoader
// (package org.cem.loader.nativebridge), so every symbol must be
// Java_org_cem_loader_nativebridge_NativeLoader_<method>. verify_jni.py derives
// this prefix from the Java file path and compares full names.
//
// Return-type contract: a JNI export that returns a Java string must return
// `jstring`, never a C++ RAII wrapper. ScopedJavaLocalRef has a non-trivial
// destructor; returning it by value while the JVM treats the result as jobject
// is ABI-incompatible and hands the Java side a dangling local reference.

#include <jni.h>

#include <string>

#include "loader/native/cem_loader.h"

namespace {

std::string ToUtf8(JNIEnv* env, jstring value) {
  if (!value) {
    return {};
  }
  const char* chars = env->GetStringUTFChars(value, nullptr);
  if (!chars) {
    return {};
  }
  std::string out(chars);
  env->ReleaseStringUTFChars(value, chars);
  return out;
}

jstring ToJavaString(JNIEnv* env, const std::string& value) {
  return env->NewStringUTF(value.c_str());
}

std::string SerializeReport(const cem_loader::LoadReport& report) {
  std::string out;
  out += "status=" + std::to_string(static_cast<int>(report.status)) + ";";
  out += "message=" + report.message + ";";
  out += "engine_build=" + report.engine_build_id + ";";
  out += "engine_abi=" + std::to_string(report.engine_abi) + ";";
  out += "caps=";
  for (size_t i = 0; i < report.capabilities.size(); ++i) {
    const auto& cap = report.capabilities[i];
    if (i) {
      out += ",";
    }
    out += cap.name + (cap.present ? ":1" : ":0");
  }
  return out;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeProbeHost(
    JNIEnv* env,
    jclass,
    jstring package_name,
    jstring version_name,
    jlong version_code) {
  auto report = cem_loader::ProbeHost(ToUtf8(env, package_name),
                                      ToUtf8(env, version_name),
                                      static_cast<int64_t>(version_code));
  return ToJavaString(env, SerializeReport(report));
}

JNIEXPORT jstring JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeInitialize(
    JNIEnv* env,
    jclass,
    jstring package_name,
    jstring version_name,
    jlong version_code,
    jstring chromium_tag,
    jstring engine_path,
    jstring data_dir,
    jstring resource_dir) {
  cem_loader::HostFingerprint host;
  host.package_name = ToUtf8(env, package_name);
  host.version_name = ToUtf8(env, version_name);
  host.version_code = static_cast<int64_t>(version_code);
  // The expected tag is compiled in; the Java layer passes the host's real
  // Chromium tag so Initialize can reject a mismatched host before dlopen.
  // Previously this assignment used the compiled-in constant for both sides,
  // which made the comparison a tautology and the safety gate inert.
  host.engine_expected_tag = CEM_EXPECTED_CHROMIUM_TAG;
  host.chromium_tag = ToUtf8(env, chromium_tag);

  cem_loader::LoadReport report;
  bool ok = cem_loader::Initialize(host, ToUtf8(env, engine_path),
                                   ToUtf8(env, data_dir),
                                   ToUtf8(env, resource_dir), &report);
  if (!ok) {
    report.status = report.status == cem_loader::LoaderStatus::kOk
                        ? cem_loader::LoaderStatus::kInternalError
                        : report.status;
  }
  return ToJavaString(env, SerializeReport(report));
}

JNIEXPORT jboolean JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeIsInitialized(JNIEnv*, jclass) {
  return cem_loader::IsInitialized() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeShutdown(JNIEnv*, jclass) {
  cem_loader::Shutdown();
}

JNIEXPORT jstring JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeLastReport(JNIEnv* env, jclass) {
  return ToJavaString(env, SerializeReport(cem_loader::LastReport()));
}

JNIEXPORT jstring JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeInstallUnpacked(
    JNIEnv* env,
    jclass,
    jlong browser_context_ptr,
    jstring extension_path) {
  // jlong -> void*: the pointer is the host's Profile.getNativeBrowserContextPointer(),
  // an opaque value to this library. 0 means the Java side could not resolve a
  // profile, and InstallUnpackedExtension reports it as such.
  void* context = reinterpret_cast<void*>(static_cast<intptr_t>(browser_context_ptr));
  std::string error = cem_loader::InstallUnpackedExtension(
      context, ToUtf8(env, extension_path));
  return ToJavaString(env, error);
}

JNIEXPORT jstring JNICALL
Java_org_cem_loader_nativebridge_NativeLoader_nativeListExtensions(
    JNIEnv* env, jclass, jlong browser_context_ptr) {
  void* context = reinterpret_cast<void*>(static_cast<intptr_t>(browser_context_ptr));
  return ToJavaString(env, cem_loader::ListExtensions(context));
}

}  // extern "C"
