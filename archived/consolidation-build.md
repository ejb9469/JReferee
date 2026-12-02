## Summary

- Centralize the 1901 starting year, 18-center solo threshold, 34 supply centers, and standard unit limit in `domain.Constants`, updating the related rule checks and encoders.
- Consolidate repeated SHA-256 operations into `io.Fingerprints`, keeping existing public helper methods compatible.
- Reuse `DBNCliFormatting` for console helpers and `HttpResponses` for browser output while retaining each server's security headers.
- Share fresh game construction through `GameFactory` and movement-generator validation and fallback handling through `MovementGenerationSupport`.
- Update the README to describe the shared utilities.

## Base

Created from the freshly fetched `origin/master` at `d158b7a4ad0c78999d678d18777ada7591f0b628`. The latest `PolicyValueSearch` changes and `GameEnder` edits are preserved; the overlapping winner check now references the shared constant.

## Validation

- Full Java source compilation passed with `javac --release 25` and the existing JetBrains annotations dependency.
- 14 focused self-check programs passed, covering scoring, policy and hybrid generation, movement models and encodings, value admission and auditing, proposal inspection, webDiplomacy parsing, neural values, search budgets, bootstrap learning, and performance reports.
- Additional smoke checks passed for known and streamed SHA-256 fingerprints, console helpers, and board HTTP output and headers.
- `git diff --cached --check` passed.

## Existing failures on updated master

Seven checks fail with `Game exceeded its execution boundary; no completed score is available`: `SelfPlayDatasetSelfCheck`, `SelfPlayRecordSelfCheck`, `AgentGameBrowserSelfCheck`, `ArchiveReplaySelfCheck`, `GameRunnerSelfCheck`, `GameEnderSelfCheck`, and `SelfPlayCacheSelfCheck`.

All seven were rerun against an unmodified copy of the updated master and produced identical failures, ignoring source line numbers. The current `GameEnder.ended()` expression also applies the random stopping-weight comparison to terminal positions. That upstream behavior is unchanged by this refactor.