# LifeLink PostgreSQL backup procedure

## What the backup utility does

Run from the repository's `lifelink_fastapi` directory. The utility reads
`LIFELINK_DATABASE_URL` (preferred) or `DATABASE_URL`, invokes the PostgreSQL
client tools, and creates a custom-format `pg_dump` archive plus a SHA-256
checksum and JSON manifest.

It:

- includes the database schemas and data selected by `pg_dump`;
- passes connection credentials through libpq environment variables rather than
  command-line arguments;
- writes the archive and sidecars with owner-only file permissions;
- validates the custom archive table of contents with `pg_restore --list`;
- never changes the source database and never runs a restore.

The archive can contain personal information, authentication records, audit
history, and other sensitive data. Store it only in an access-controlled,
encrypted backup location. Do not commit backup files or manifests containing
operational metadata to Git.

## Create a backup

Install PostgreSQL client tools (`pg_dump` and `pg_restore`) compatible with the
database server's major version. Then set the connection string in the local
shell or secret manager; do not paste it into chat or commit it.

~~~bash
cd lifelink_fastapi
export LIFELINK_DATABASE_URL='postgresql://BACKUP_USER:PASSWORD@HOST:5432/DATABASE?sslmode=require'
python scripts/backup_postgres.py --output-dir /secure/lifelink-backups
~~~

The command creates:

- `lifelink-<UTC timestamp>.dump` — custom-format database archive;
- `lifelink-<UTC timestamp>.dump.sha256` — archive checksum;
- `lifelink-<UTC timestamp>.dump.json` — database name, timestamp, archive size,
  checksum, and validation status.

Copy the completed files to the organization's encrypted off-host backup
storage. Apply the organization's retention policy and periodically verify the
checksum after transfer. Keep backup access separate from ordinary application
credentials.

The tool deliberately does not create a backup from the hosted environment
automatically, upload it to a third party, or delete old backups. The isolated
PostgreSQL CI rehearsal also creates a synthetic source database, runs this
backup utility, restores the archive into a fresh disposable database, and
checks that the seeded rows survive the round trip. A successful
`pg_restore --list` confirms the archive can be read; it is **not** a restore
rehearsal and does not prove that the application can run from the restored DB.

## Required restore rehearsal

Perform a restore rehearsal against a newly created, disposable PostgreSQL
database with the same major version and required extensions as the source.
Never use a production connection string as the restore target.

1. Verify the archive checksum against its `.sha256` file.
2. Create a new empty local/disposable database and install required extensions
   (including PostGIS where the schema requires it).
3. Restore into that empty database:

   ~~~bash
   pg_restore --exit-on-error --no-owner \
     --dbname="$LIFELINK_RESTORE_DATABASE_URL" \
     /secure/lifelink-backups/lifelink-<UTC timestamp>.dump
   ~~~

   Preserve ACLs during the rehearsal. Before restoring, create any required
   provider roles in the disposable database with the intended least-privilege
   attributes (for example, non-login `anon`, `authenticated`, and `service_role`
   roles). Never grant `BYPASSRLS` to a role in a shared or production database
   merely to make a restore succeed.

4. Run the read-only schema preflight and schema fingerprint against the restored
   database itself, using its connection URL only in the local environment:
   `LIFELINK_DATABASE_URL="$LIFELINK_RESTORE_DATABASE_URL" python scripts/security_migration_preflight.py`
   and `LIFELINK_DATABASE_URL="$LIFELINK_RESTORE_DATABASE_URL" python scripts/security_schema_fingerprint.py`.
   Then perform the documented read/write smoke checks against the disposable
   restore. The automated PostgreSQL test suites create their own isolated
   databases; their passing results do not validate this restored database.
5. Record the source backup checksum, PostgreSQL version, restore duration,
   test results, and any excluded provider-managed objects in the operations
   record. Remove the disposable database only after preserving the test report.

A normal `pg_dump` archive is database-scoped. It does not back up PostgreSQL
cluster-wide roles or provider control-plane configuration. Supabase-managed
authentication, extensions, secrets, storage objects, edge functions, and other
provider resources may require separate provider-supported backup procedures.
Do not assume this file alone is a complete Supabase project backup.

## Current verification boundary

The repository utility tests validate safe command construction, private file
permissions, archive listing, checksum generation, and failure cleanup. The
isolated PostgreSQL integration rehearsal verifies a real local dump/restore
round trip with synthetic data. Neither proves that a real hosted database has
been backed up or restored. Production backup execution, off-site storage,
retention verification, and a successful restore rehearsal remain operational
release gates.
