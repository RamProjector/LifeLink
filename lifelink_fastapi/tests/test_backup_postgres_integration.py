from __future__ import annotations

import asyncio
import shutil
import subprocess
import tempfile
import uuid
from urllib.parse import parse_qs, urlencode, urlsplit

import asyncpg
import pytest

from scripts.backup_postgres import create_backup, libpq_environment

pgserver = pytest.importorskip("pgserver")


def test_custom_backup_restores_into_a_fresh_disposable_postgres_database(tmp_path):
    pg_dump = shutil.which("pg_dump")
    pg_restore = shutil.which("pg_restore")
    if not pg_dump or not pg_restore:
        pytest.skip("PostgreSQL client tools are required for backup/restore integration")

    server = pgserver.get_server(tempfile.mkdtemp(prefix="lifelink-backup-restore-"))
    host = parse_qs(urlsplit(server.get_uri()).query)["host"][0]
    suffix = uuid.uuid4().hex[:12]
    source_name = f"lifelink_backup_source_{suffix}"
    target_name = f"lifelink_backup_restore_{suffix}"

    async def exercise_restore() -> None:
        admin = await asyncpg.connect(user="postgres", database="postgres", host=host)
        try:
            await admin.execute(f'CREATE DATABASE "{source_name}"')
            await admin.execute(f'CREATE DATABASE "{target_name}"')

            source = await asyncpg.connect(user="postgres", database=source_name, host=host)
            try:
                await source.execute(
                    "CREATE TABLE backup_probe (id integer PRIMARY KEY, payload text NOT NULL)"
                )
                await source.executemany(
                    "INSERT INTO backup_probe (id, payload) VALUES ($1, $2)",
                    [(1, "synthetic-row-one"), (2, "synthetic-row-two")],
                )
            finally:
                await source.close()

            source_url = f"postgresql://postgres@/{source_name}?{urlencode({'host': host})}"
            archive, checksum, manifest = create_backup(source_url, tmp_path / "backup")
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
                    "--no-acl",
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
            finally:
                await restored.close()
        finally:
            await admin.execute(f'DROP DATABASE IF EXISTS "{target_name}"')
            await admin.execute(f'DROP DATABASE IF EXISTS "{source_name}"')
            await admin.close()

    try:
        asyncio.run(exercise_restore())
    finally:
        server.cleanup()
