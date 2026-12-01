from __future__ import annotations

import asyncio
import os
import re
import shutil
import subprocess
import tempfile
import uuid
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urlsplit

import asyncpg
import pytest

from scripts.backup_postgres import create_backup, libpq_environment

pgserver = pytest.importorskip("pgserver")


def _matching_postgres_client(tool: str, server_major: int) -> str:
    candidate = Path("/usr/lib/postgresql") / str(server_major) / "bin" / tool
    executable = str(candidate) if candidate.is_file() else shutil.which(tool)
    if not executable:
        raise RuntimeError(f"PostgreSQL {server_major} client tool {tool} is required")
    version = subprocess.run(
        [executable, "--version"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    match = re.search(r"\(PostgreSQL\)\s+(\d+)", version)
    if not match or int(match.group(1)) != server_major:
        raise RuntimeError(f"{tool} must match disposable PostgreSQL server major {server_major}")
    return executable


def test_custom_backup_restores_into_a_fresh_disposable_postgres_database(tmp_path):
    server = pgserver.get_server(tempfile.mkdtemp(prefix="lifelink-backup-restore-"))
    host = parse_qs(urlsplit(server.get_uri()).query)["host"][0]
    suffix = uuid.uuid4().hex[:12]
    source_name = f"lifelink_backup_source_{suffix}"
    target_name = f"lifelink_backup_restore_{suffix}"
    reader_role = f"lifelink_backup_reader_{suffix}"

    async def exercise_restore() -> None:
        admin = await asyncpg.connect(user="postgres", database="postgres", host=host)
        try:
            server_version_num = int(await admin.fetchval("SHOW server_version_num"))
            server_major = server_version_num // 10000
            try:
                pg_dump = _matching_postgres_client("pg_dump", server_major)
                pg_restore = _matching_postgres_client("pg_restore", server_major)
            except RuntimeError as exc:
                if os.getenv("CI", "").strip().lower() in {"1", "true", "yes"}:
                    raise
                pytest.skip(str(exc))
            await admin.execute(f'CREATE DATABASE "{source_name}"')
            await admin.execute(f'CREATE DATABASE "{target_name}"')
            await admin.execute(f'CREATE ROLE "{reader_role}" NOLOGIN')

            source = await asyncpg.connect(user="postgres", database=source_name, host=host)
            try:
                await source.execute(
                    "CREATE TABLE backup_probe (id integer PRIMARY KEY, payload text NOT NULL)"
                )
                await source.executemany(
                    "INSERT INTO backup_probe (id, payload) VALUES ($1, $2)",
                    [(1, "synthetic-row-one"), (2, "synthetic-row-two")],
                )
                await source.execute(f'GRANT SELECT ON TABLE public.backup_probe TO "{reader_role}"')
            finally:
                await source.close()

            source_url = f"postgresql://postgres@/{source_name}?{urlencode({'host': host})}"
            archive, checksum, manifest = create_backup(
                source_url,
                tmp_path / "backup",
                pg_dump_executable=pg_dump,
                pg_restore_executable=pg_restore,
            )
            assert archive.is_file()
            assert checksum.is_file()
            assert manifest.is_file()

            restore_env, parsed_database = libpq_environment(source_url)
            assert parsed_database == source_name
            restore_env["PGDATABASE"] = target_name
            restore_result = subprocess.run(
                [
                    pg_restore,
                    "--exit-on-error",
                    "--no-owner",
                    "--dbname",
                    target_name,
                    str(archive),
                ],
                env=restore_env,
                check=False,
                capture_output=True,
                text=True,
            )
            assert restore_result.returncode == 0, restore_result.stderr

            restored = await asyncpg.connect(user="postgres", database=target_name, host=host)
            try:
                rows = await restored.fetch(
                    "SELECT id, payload FROM backup_probe ORDER BY id"
                )
                assert [(row["id"], row["payload"]) for row in rows] == [
                    (1, "synthetic-row-one"),
                    (2, "synthetic-row-two"),
                ]
                acl_restored = await restored.fetchval(
                    "SELECT has_table_privilege($1, 'public.backup_probe', 'SELECT')",
                    reader_role,
                )
                assert acl_restored is True
            finally:
                await restored.close()
        finally:
            await admin.execute(f'DROP DATABASE IF EXISTS "{target_name}"')
            await admin.execute(f'DROP DATABASE IF EXISTS "{source_name}"')
            await admin.execute(f'DROP ROLE IF EXISTS "{reader_role}"')
            await admin.close()

    try:
        asyncio.run(exercise_restore())
    finally:
        server.cleanup()
