# Contributing to Chromorph

## Release checks

Read [Release engineering](docs/RELEASE.md) and [Signing](docs/SIGNING.md). Run `python tests/test_release.py` on every platform and `python tests/test_signing.py` on an isolated Android builder. Never send a signing credential to a pull request runner. Upstream sync changes pins through reviewed PRs, not product versions or tags.

Thanks for looking. Chromorph is a research project first; please read the
constraints below before opening a pull request — several things that would
be normal in other projects are explicitly out of bounds here.

## Ground rules

1. **Do not reimplement the extension system.** Upstream Chromium and Thorium
   sources are pinned and kept intact. This repository maintains the graft
   layer only. A PR that duplicates upstream extension machinery will be
   declined.
2. **Do not call native addresses you have not verified.** See
   [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md). The allowed mechanism is:
   resolve the method through the VM, read the function pointer the VM
   registered, check that it lies in the host's executable mapping, call it,
   and require the result to agree with the VM-mediated call. Addresses
   inferred from an orderfile or an unwind table must never be invoked.
3. **Never mix C++ objects across versions.** Do not load a second
   `libchrome.so`, do not initialise host singletons twice, and do not take a
   pointer from one Chrome build and use it in another.
4. **Do not add an unrelated management UI, a mock API, or a home-grown
   JavaScript runtime.** Those are not gaps; they are out of scope.
5. **Keep every measured claim test-locked.** If you change a constant the
   analysis depends on (for example the `J/N` mux switch number), update the
   evidence and the check that verifies it together.

## Development setup

Python 3.11+, no third-party packages.

```bash
python tests/run_tests.py          # should be green on a fresh clone
python tests/run_tests.py --strict # fails if an optional input is missing
```

Some checks need inputs that are not in git and are skipped when absent:

| Check | Needs |
|---|---|
| `verify_mangling`, `syntax_check_native` | Android NDK (`ANDROID_SDK_ROOT`) |
| `host_interface_identify --check` | `artifacts/` evidence (regenerate with `tools/analysis/`) |
| `extensions_closure --check` | `upstream/chromium-158` checkout |
| `api_contract`, `test_patch_application` | network access |

A `SKIP` is not a pass: run `--strict` on a machine that has the inputs before
you rely on a green result.

## What a good PR looks like

- One concern per PR, with a message that says what was measured or fixed and
  why, not just what changed.
- New behaviour that touches the host comes with evidence (log line, analysis
  output) and, where possible, a test that would fail if it regressed.
- Documentation updated in the same PR when a measured fact changes.
- No secrets, no keystores, no `builds/` or `artifacts/` bulk output. The
  `.gitignore` already excludes them; do not force-add.

## Licensing

By contributing you agree that your contribution is licensed under
GPL-3.0-or-later (see [`LICENSE`](LICENSE)). Do not paste code from a project
whose license is incompatible with GPL-3.0. The reference-only GPL-2.0
sources are listed in [`NOTICE`](NOTICE); they may be read but code must not
be copied from them without a license review.

## Reporting bugs

Open an issue with the template. Include the Chrome version, the device ABI,
the module version, and the relevant `CEM`/`Chromorph` log lines. A report that
says "it does not work" without a log line cannot be acted on.

For security issues, follow [`SECURITY.md`](SECURITY.md) instead of filing a
public issue.
