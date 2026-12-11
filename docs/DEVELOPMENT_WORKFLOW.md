# LifeLink development and CI workflow

**Updated:** 11 December 2026

This document records the repository's workflow boundaries so routine implementation does not repeatedly run the same expensive work.

## Workflow responsibilities

| Workflow | Responsibility | Trigger policy |
|---|---|---|
| Validate cloud package | FastAPI tests, backend lint/type checks, Android lint/Detekt/Spotless/unit tests, admin-web checks, and Docker build | Main pushes and pull requests; documentation-only main pushes are excluded. Pull-request validation remains unconditional. |
| Build Android APKs | Package debug, instrumentation-test, and isolated fake-backend UI-test APKs in one Gradle invocation and publish all artifacts | Main pushes and pull requests affecting `LifeLinkAndroid/**` or this workflow. Does not repeat unit tests or lint. |
| Android Debug + Release Build | Signed release packaging, with optional debug packaging for manual dispatch | Version tags matching `v*` automatically build only the signed release APK; manual dispatch can build debug, release, or both. |
| CodeQL | Python and Kotlin/Java static security analysis | Main pushes, pull requests, and weekly schedule; documentation-only main pushes are excluded. Pull-request analysis remains enabled. |
| Security scan | Full-history secret scanning | Pushes, pull requests, weekly schedule, and manual dispatch. Keep this enabled for documentation changes because secrets can be introduced in text files. |
| PostgreSQL migration rehearsal | Rehearse selected migrations and backup/restore invariants against disposable PostgreSQL | Only relevant SQL, migration, preflight, fingerprint, and backup files; also manually dispatchable. |
| Critical bug bot | Record default-branch failures from the selected release-blocking workflows | Appends repeated failures to one open issue per workflow instead of creating a new issue for every commit. Never closes issues automatically. |

## Implementation rules

1. Inspect the current `main` head, relevant existing implementation, migrations, API contracts, open PRs, and recent workflow results before changing code.
2. Reuse existing screens, repositories, services, and database structures where they already satisfy the requirement. Do not create parallel implementations without a demonstrated need.
3. Complete one feature slice end-to-end before moving to the next: UI, state, API, persistence, authorization, error states, and regression coverage.
4. Keep Android packaging separate from quality validation. The validation workflow owns lint, static analysis, and unit tests; the APK workflow builds all required debug and fake-backend APK artifacts in one Gradle invocation.
5. Run release packaging automatically for version tags and retain manual dispatch for ad-hoc builds. Do not build a release APK on every ordinary Android commit.
6. Keep pull-request checks unconditional where branch protection may require them. The documentation-only path exclusions apply to main-branch push events only.
7. Keep security scanning enabled for every push and pull request, including documentation-only changes.
8. Group related workflow-file edits into one logical commit when possible. Avoid successive tiny commits that repeatedly cancel expensive in-progress checks.
9. Do not bypass failing or pending checks, weaken permissions, skip security gates, or automatically close failure issues.
10. Do not run destructive production database changes without explicit approval. Verify the live migration ledger and take a verified backup before any production migration.
11. Comprehensive application testing is a separate final phase after the requested implementation batch is complete. Do not treat a successful build or CI job as proof that all user workflows have been tested on a real device or live services.
12. Report implementation, commit, CI, deployment, and live-device verification as separate states. Never mark a feature complete based only on a screen or a successful compilation.

## Current workflow optimization changes

- Critical CI issues are grouped by workflow and default branch. Later failure runs are appended with their own run links, commit SHAs, and failed-job details. Duplicate event delivery is checked against both the issue body and comments.
- Android Debug + Release Build runs only its signed release job on version tags; manual dispatch can optionally build debug too.
- Android APK packaging no longer repeats unit tests and lint already owned by Validate cloud package.
- Debug, instrumentation-test, and fake-backend UI-test APKs are packaged in one job and one Gradle invocation; the redundant standalone UI-test APK workflow and duplicate manual debug-only workflow were removed.
- Validate cloud package no longer builds a duplicate debug APK; Android packaging owns that artifact.
- Documentation-only changes skip the expensive main-branch application validation and CodeQL push workflows. Pull-request checks remain enabled, and the full-history secret scan still runs.
- Android validation uses a shallow checkout and fetches only the `origin/main` ref needed by the Spotless ratchet, avoiding a full-history clone.
- Android workflows use the current Node.js 24-compatible Gradle setup and cache actions to avoid legacy Node.js runtime warnings on hosted runners.

## Android build triggers

- Android validation and debug APK packaging run automatically for relevant pushes to `main` and pull requests that change Android source or the packaging workflow.
- Version tags matching `v*` automatically build the signed release APK only; manual dispatch remains available for debug, release, or both.
- Release signing secrets are isolated to the release job; without the production keystore, the workflow warns and does not upload an unsigned release APK as a distributable artifact.
