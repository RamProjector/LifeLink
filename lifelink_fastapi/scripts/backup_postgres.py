#!/usr/bin/env python3
"""Create and validate a private, portable PostgreSQL custom-format backup.

The connection string is read from LIFELINK_DATABASE_URL (preferred) or
DATABASE_URL. Credentials are passed to libpq through environment variables,
not command-line arguments. This tool does not restore or mutate the source DB.
"""
from __future__ import annotations

import argparse
import hashlib
import ipaddress
import json
import os
import shutil
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import parse_qsl, unquote, urlsplit


class BackupError(RuntimeError):
    """Safe, bounded backup failure that may be reported to the CLI user."""


def _is_local_database_host(host: str) -> bool:
    if host.startswith("/"):
        return True
    if host.lower() == "localhost" or host.lower().endswith(".localhost"):
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def libpq_environment(database_url: str) -> tuple[dict[str, str], str]:
    """Translate a PostgreSQL URL into libpq environment without exposing secrets."""
    parts = urlsplit(database_url)
    if parts.scheme not in {"postgres", "postgresql", "postgresql+asyncpg"}:
        raise ValueError("LIFELINK_DATABASE_URL must use a PostgreSQL URL")
    query = dict(parse_qsl(parts.query, keep_blank_values=True))
    host = parts.hostname or query.get("host")
    if not host:
        raise ValueError("The PostgreSQL URL must include a host")
    database_name = unquote(parts.path.lstrip("/"))
    if not database_name:
        raise ValueError("The PostgreSQL URL must include a database name")
    try:
        port = parts.port or int(query.get("port", "5432"))
    except ValueError as exc:
        raise ValueError("PostgreSQL port must be an integer") from exc
    if not 1 <= port <= 65535:
        raise ValueError("PostgreSQL port must be between 1 and 65535")

    # Ignore inherited libpq configuration: PGHOSTADDR, PGSERVICE, PGOPTIONS,
    # PGPASSFILE, and related variables must not silently redirect this backup.
    env = {key: value for key, value in os.environ.items() if not key.startswith("PG")}
    env["PGHOST"] = host
    env["PGPORT"] = str(port)
    env["PGDATABASE"] = database_name
    if parts.username:
        env["PGUSER"] = unquote(parts.username)
    else:
        env.pop("PGUSER", None)
    if parts.password is not None:
        env["PGPASSWORD"] = unquote(parts.password)
    else:
        env.pop("PGPASSWORD", None)

    sslmode = query.get("sslmode") or query.get("ssl")
    if not sslmode and not _is_local_database_host(host):
        sslmode = "require"
    if sslmode:
        allowed_ssl_modes = {"disable", "allow", "prefer", "require", "verify-ca", "verify-full"}
        if sslmode not in allowed_ssl_modes:
            raise ValueError("Unsupported PostgreSQL SSL mode")
        env["PGSSLMODE"] = sslmode
    if query.get("connect_timeout"):
        timeout = query["connect_timeout"]
        if not timeout.isdigit() or int(timeout) < 1:
            raise ValueError("PostgreSQL connect_timeout must be a positive integer")
        env["PGCONNECT_TIMEOUT"] = timeout
    if query.get("application_name"):
        env["PGAPPNAME"] = query["application_name"]
    return env, database_name


def _run(command: list[str], env: dict[str, str]) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(
            command,
            env=env,
            check=True,
            capture_output=True,
            text=True,
        )
    except subprocess.CalledProcessError as exc:
        executable = Path(command[0]).name
        raise BackupError(f"{executable} failed with exit code {exc.returncode}") from exc


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def create_backup(
    database_url: str,
    output_dir: Path,
    *,
    pg_dump_executable: str | None = None,
    pg_restore_executable: str | None = None,
) -> tuple[Path, Path, Path]:
    """Create a custom-format backup, verify its TOC, and write integrity metadata."""
    try:
        env, database_name = libpq_environment(database_url)
    except ValueError as exc:
        raise BackupError("PostgreSQL connection settings are invalid") from exc
    pg_dump = pg_dump_executable or shutil.which("pg_dump")
    pg_restore = pg_restore_executable or shutil.which("pg_restore")
    if not pg_dump or not pg_restore:
        raise BackupError("PostgreSQL client tools pg_dump and pg_restore are required")

    output_dir_existed = output_dir.exists()
    output_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    if output_dir_existed:
        if output_dir.stat().st_mode & 0o077:
            raise BackupError("Existing backup directory must not grant group or other access")
    else:
        output_dir.chmod(0o700)
    created_at = datetime.now(timezone.utc)
    stamp = created_at.strftime("%Y%m%dT%H%M%SZ")
    archive = output_dir / f"lifelink-{stamp}.dump"
    checksum_file = archive.with_suffix(".dump.sha256")
    manifest_file = archive.with_suffix(".dump.json")
    if any(path.exists() for path in (archive, checksum_file, manifest_file)):
        raise BackupError("A backup with this timestamp already exists")

    temporary_paths: list[Path] = []
    try:
        with tempfile.NamedTemporaryFile(
            prefix=".lifelink-backup-",
            suffix=".dump.tmp",
            dir=output_dir,
            delete=False,
        ) as temporary:
            archive_temp = Path(temporary.name)
        temporary_paths.append(archive_temp)
        archive_temp.chmod(0o600)

        _run(
            [
                pg_dump,
                "--format=custom",
                "--no-owner",
                "--no-password",
                "--file",
                str(archive_temp),
            ],
            env,
        )
        if not archive_temp.is_file() or archive_temp.stat().st_size == 0:
            raise BackupError("pg_dump produced an empty backup")

        # Listing the archive catches truncated or invalid custom-format output.
        _run([pg_restore, "--list", str(archive_temp)], env)
        checksum = _sha256(archive_temp)
        manifest = {
            "format": "postgresql-custom",
            "created_at": created_at.isoformat(),
            "database": database_name,
            "archive": archive.name,
            "size_bytes": archive_temp.stat().st_size,
            "sha256": checksum,
            "archive_list_validated": True,
            "restore_rehearsal_completed": False,
            "acl_state_included": True,
        }

        with tempfile.NamedTemporaryFile(
            prefix=f".{checksum_file.name}.",
            suffix=".tmp",
            dir=output_dir,
            delete=False,
        ) as checksum_temporary:
            checksum_temp = Path(checksum_temporary.name)
        temporary_paths.append(checksum_temp)
        with tempfile.NamedTemporaryFile(
            prefix=f".{manifest_file.name}.",
            suffix=".tmp",
            dir=output_dir,
            delete=False,
        ) as manifest_temporary:
            manifest_temp = Path(manifest_temporary.name)
        temporary_paths.append(manifest_temp)
        checksum_temp.write_text(f"{checksum}  {archive.name}\n", encoding="ascii")
        manifest_temp.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        checksum_temp.chmod(0o600)
        manifest_temp.chmod(0o600)

        # Hard-link publication is atomic and refuses to overwrite a target
        # created by a concurrent backup process after the initial collision check.
        published_paths: list[Path] = []
        try:
            for temporary_path, final_path in (
                (archive_temp, archive),
                (checksum_temp, checksum_file),
                (manifest_temp, manifest_file),
            ):
                os.link(temporary_path, final_path)
                published_paths.append(final_path)
        except Exception:
            for published_path in published_paths:
                published_path.unlink(missing_ok=True)
            raise
        for temporary_path in temporary_paths:
            temporary_path.unlink(missing_ok=True)
        temporary_paths.clear()
        return archive, checksum_file, manifest_file
    finally:
        for path in temporary_paths:
            path.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("backups"),
        help="private directory for the dump and integrity metadata (default: ./backups)",
    )
    args = parser.parse_args()
    database_url = os.getenv("LIFELINK_DATABASE_URL") or os.getenv("DATABASE_URL")
    if not database_url:
        parser.error("set LIFELINK_DATABASE_URL (preferred) or DATABASE_URL")
    try:
        archive, checksum, manifest = create_backup(database_url, args.output_dir)
    except Exception as exc:
        # Exception text may contain a DSN, host, local path, or provider detail.
        # Emit a stable failure code without leaking connection or filesystem data.
        safe_reason = str(exc) if isinstance(exc, BackupError) else None
        print(
            json.dumps(
                {
                    "error": "backup_failed",
                    "error_type": type(exc).__name__,
                    "message": "backup could not be completed; exception details withheld",
                    "reason": safe_reason,
                },
                sort_keys=True,
            ),
            file=sys.stderr,
        )
        return 1
    print(f"Backup created: {archive}")
    print(f"Checksum: {checksum}")
    print(f"Manifest: {manifest}")
    print("Archive listing validated; a restore rehearsal is still required.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
