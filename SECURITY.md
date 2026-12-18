# Security Policy

## Release integrity

Only trust paired APKs from [GitHub Releases](https://github.com/100pangci/Chromorph/releases). Verify both APK certificates against the independently reviewed `release-certificates.json`; null means no trusted release identity yet. A checksum downloaded beside a binary is not proof of origin. Stop installation on a mismatch and report privately. Do not attach keystores, passwords or raw device logs. See [signing and recovery](docs/SIGNING.md).

## What this project does to a browser process

Chromorph attaches to the Chrome browser process through LSPosed and installs
hooks, and native code reads host objects through the host's own registered
JNI entries. That is a privileged position: a defect here can crash the
browser, leak data across profiles, or corrupt host state.

The project therefore treats the following as security-relevant, not as
ordinary bugs:

- Any native call to an address that was not verified to lie in the host's
  executable mapping and to agree with the VM-mediated call.
- Loading a second `libchrome.so`, or otherwise creating duplicate host
  singletons.
- Reading or using a `WebContents` handle after its Java object has been
  weakly collected.
- Anything that reads browsing data, credentials, or profile state.
- A hook that can throw into the host and crash it on launch.

The normative rules are in [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md).
A change that violates them is rejected regardless of whether it appears to
work.

## Supported versions

This is a research-stage project with no released binaries. There are no
supported versions and no security backports. The `main` branch is the only
line of development.

## Reporting a vulnerability

Do **not** open a public issue for a security problem.

Use GitHub's private reporting: go to the repository's **Security** tab and
choose **Report a vulnerability**. Include:

- the Chrome version and the device ABI,
- what the module did and what you expected,
- the narrowest reproduction you have,
- the relevant log lines (they are prefixed `CEM` at present).

You will get an acknowledgement when the report is read. Because this is a
volunteer research project, no response time is promised.

## Scope

In scope: the module, the native loader, the host probe, and the build and
analysis tooling in this repository.

Out of scope: vulnerabilities in Chrome, Chromium, LSPosed, Xposed, Android,
or any upstream dependency. Report those to the respective projects. A bug
that only reproduces because a host or module was modified outside this
repository is also out of scope.

## No warranty

Chromorph is distributed under GPL-3.0-or-later **without any warranty**, as
stated in [`LICENSE`](LICENSE). Running a module that hooks a browser process
carries risk; you run it on your own devices at your own risk.
