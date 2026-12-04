# LifeLink hosted schema reconciliation — sanitized record

**Public-repository copy.** This document intentionally omits the hosted Supabase
project reference, region, migration-ledger contents, role inventory, permission
counts, effective grants, and object-by-object production gaps. Those details are
operationally sensitive and belong in the organization's access-controlled
operations record, not in this public repository.

## Safety boundary

The historical inspection was read-only. It did not apply SQL, alter grants,
assign roles, change Supabase Auth settings, change secrets, or deploy services.

A hosted migration ledger must not be treated as proof of the actual schema state.
A database can contain objects that are absent from its migration ledger, or have
partially applied definitions. Reconciliation must compare catalog definitions,
constraints, indexes, triggers, RLS policies, grants, and relevant data effects.

## Required reconciliation procedure

1. Capture a read-only schema fingerprint using an approved least-privilege
   inspection identity and store the output in the restricted operations record.
2. Compare the fingerprint with every reviewed migration, including exact index
   definitions, trigger/function bodies, RLS state, and effective ACLs.
3. Build a sanitized production-shape clone. Preserve schema shape and relevant
   role/permission data relationships without copying personal data or secrets.
4. Rehearse each migration independently in dependency order. Record before/after
   fingerprints and data-effect checks.
5. Verify the actual Render runtime database identity and its required privileges.
   Do not infer that identity from a provider role name or a successful preflight.
6. Create a verified backup and complete a disposable restore rehearsal before
   any hosted DDL. The automated CI migration rehearsal is not a substitute for
   restoring the actual hosted backup.
7. Obtain explicit production authorization before applying migrations, changing
   grants, assigning roles, changing Auth settings, or deploying.

## Current release boundary

- Do not replay numbered migrations as a batch against an existing hosted database.
- Do not use application startup as a production migration mechanism.
- Keep RBAC enforcement in observe mode until approved administrator assignments
  and non-production enforcement acceptance are complete.
- Keep the consolidated security PR unmerged until independent review, exact-head
  CI, backup/restore evidence, operational acceptance, and explicit rollout approval
  are all recorded.
- A CI pass proves only the checks executed against that exact commit. It does not
  prove hosted schema reconciliation, backup restoration, Render least privilege,
  MFA recovery acceptance, Web Push receipt, or deployed scanner health.

This public copy is a process guide, not a production deployment instruction.
