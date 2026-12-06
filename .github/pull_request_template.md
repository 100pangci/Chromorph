## What this changes

<!-- One paragraph. Say what was measured or fixed, not just what files moved. -->

## Why

<!-- The problem, the failed behaviour, or the measurement that motivates it. -->

## Evidence

<!-- Log lines, tool output, or the test that locks the change. -->

## Checks

- [ ] `python tests/run_tests.py` passes
- [ ] `python tests/run_tests.py --strict` passes on a machine with the optional inputs (NDK, `artifacts/`, `upstream/`)
- [ ] No secrets, keystores, `builds/`, or bulk `artifacts/` output added
- [ ] If a measured constant changed, its evidence and its `--check` were updated together

## Graft rules

- [ ] Does not reimplement the extension system
- [ ] Does not call an unverified native address, load a second `libchrome.so`, or duplicate host singletons
- [ ] Any new host access is documented in `docs/NATIVE_GRAFT.md`
