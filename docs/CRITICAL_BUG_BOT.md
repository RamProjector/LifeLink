# Critical bug bot

LifeLink uses a GitHub Actions workflow to record release-blocking CI failures on the default branch. It groups repeated failures by workflow so the issue tracker stays useful during active implementation.

## What it watches

The bot listens for completed runs of:

- `Validate cloud package`
- `Build Android APKs`
- `Android Debug + Release Build`

It creates or updates an issue only when one of these workflows fails on the repository's default branch. Pull-request failures and manually triggered diagnostics are excluded from this issue automation.

## What it records

Each failure report includes the workflow name, run number, commit SHA, branch, direct workflow link, artifact link, and failed job names. The issue is labeled `critical` and `automated`. Reports do not include credentials, donor identifiers, coordinates, or medical information.

## Issue grouping and duplicate prevention

There is one open critical issue per workflow name and default branch, rather than one issue per failing commit. The first failure creates the issue. Later failures of the same workflow are appended as comments with their own run links, commit SHAs, and failed-job details.

The bot checks whether a run ID is already present in the issue comments before appending it, so a repeated delivery does not duplicate the same run report. Existing historical per-commit issues are not automatically migrated or closed.

## Resolution

The bot does not close issues automatically. A maintainer investigates the root cause, records the fixing commit, and closes the grouped issue only after a subsequent relevant run passes. A later failure creates a new grouped issue if the previous one has already been closed.

## Permissions and safety

The workflow has read-only access to Actions and repository contents and write access to issues. It does not alter code, deployments, database records, or user accounts. It ensures the two labels it uses exist.
