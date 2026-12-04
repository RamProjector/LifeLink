from __future__ import annotations

import hashlib
import json
import subprocess
import threading
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime as DateTime
from pathlib import Path

import pytest

from scripts import backup_postgres


def test_libpq_environment_decodes_credentials_without_putting_them_in_args(monkeypatch):
    monkeypatch.setenv("PGPASSWORD", "must-not-leak")
    env, database = backup_postgres.libpq_environment(
        "postgresql+asyncpg://backup-user:p%40ss%23word@db.example.test:6543/lifelink"
        "?sslmode=require&connect_timeout=7&application_name=LifeLink%20backup"
    )

    assert database == "lifelink"
    assert env["PGHOST"] == "db.example.test"
    assert env["PGPORT"] == "6543"
    assert env["PGUSER"] == "backup-user"
    assert env["PGPASSWORD"] == "p@ss#word"
    assert env["PGSSLMODE"] == "require"
    assert env["PGCONNECT_TIMEOUT"] == "7"
    assert env["PGAPPNAME"] == "LifeLink backup"


def test_libpq_environment_ignores_inherited_libpq_settings_and_uses_local_default(monkeypatch):
    monkeypatch.setenv("PGHOSTADDR", "192.0.2.1")
    monkeypatch.setenv("PGSERVICE", "unrelated-service")
    env, _ = backup_postgres.libpq_environment("postgresql://backup-user@localhost/lifelink")
    assert "PGHOSTADDR" not in env
    assert "PGSERVICE" not in env
    assert "PGSSLMODE" not in env


def test_libpq_environment_requires_tls_for_remote_hosts_and_preserves_explicit_modes():
    remote, _ = backup_postgres.libpq_environment("postgresql://backup-user@db.example.test/lifelink")
    explicit_local, _ = backup_postgres.libpq_environment(
        "postgresql://backup-user@localhost/lifelink?sslmode=disable"
    )
    assert remote["PGSSLMODE"] == "require"
    assert explicit_local["PGSSLMODE"] == "disable"


def test_libpq_environment_removes_inherited_password_when_url_has_none(monkeypatch):
    monkeypatch.setenv("PGPASSWORD", "unrelated-secret")
    env, database = backup_postgres.libpq_environment(
        "postgresql://backup-user@localhost/lifelink"
    )

    assert database == "lifelink"
    assert "PGPASSWORD" not in env


def test_create_backup_validates_archive_and_writes_private_integrity_files(tmp_path, monkeypatch):
    commands: list[list[str]] = []
    environments: list[dict[str, str]] = []

    monkeypatch.setattr(backup_postgres.shutil, "which", lambda name: f"/usr/bin/{name}")

    def fake_run(command, *, env, check, capture_output, text):
        commands.append(command)
        environments.append(env)
        if Path(command[0]).name == "pg_dump":
            archive_path = Path(command[command.index("--file") + 1])
            archive_path.write_bytes(b"synthetic custom-format archive")
        else:
            assert command[1:3] == ["--list", str(Path(command[-1]))]
        return subprocess.CompletedProcess(command, 0, stdout="validated", stderr="")

    monkeypatch.setattr(backup_postgres.subprocess, "run", fake_run)
    archive, checksum_file, manifest_file = backup_postgres.create_backup(
        "postgresql://backup-user:secret@localhost/lifelink",
        tmp_path / "private-backups",
    )

    assert archive.read_bytes() == b"synthetic custom-format archive"
    expected_hash = hashlib.sha256(archive.read_bytes()).hexdigest()
    assert checksum_file.read_text(encoding="ascii") == f"{expected_hash}  {archive.name}\n"
    manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
    assert manifest["database"] == "lifelink"
    assert manifest["sha256"] == expected_hash
    assert manifest["archive_list_validated"] is True
    assert manifest["restore_rehearsal_completed"] is False
    assert manifest["acl_state_included"] is True
    assert archive.stat().st_mode & 0o777 == 0o600
    assert checksum_file.stat().st_mode & 0o777 == 0o600
    assert manifest_file.stat().st_mode & 0o777 == 0o600
    assert (tmp_path / "private-backups").stat().st_mode & 0o777 == 0o700
    assert len(commands) == 2
    assert Path(commands[0][0]).name == "pg_dump"
    assert "--format=custom" in commands[0]
    assert "--no-owner" in commands[0]
    assert "--no-acl" not in commands[0]
    assert Path(commands[1][0]).name == "pg_restore"
    assert "--list" in commands[1]
    assert all("secret" not in " ".join(command) for command in commands)
    assert all(env["PGPASSWORD"] == "secret" for env in environments)


def test_create_backup_removes_partial_archive_when_dump_fails(tmp_path, monkeypatch):
    monkeypatch.setattr(backup_postgres.shutil, "which", lambda name: f"/usr/bin/{name}")

    def fake_run(command, *, env, check, capture_output, text):
        if Path(command[0]).name == "pg_dump":
            Path(command[command.index("--file") + 1]).write_bytes(b"partial")
            raise subprocess.CalledProcessError(1, command)
        raise AssertionError("pg_restore must not run after pg_dump fails")

    monkeypatch.setattr(backup_postgres.subprocess, "run", fake_run)
    with pytest.raises(RuntimeError, match="pg_dump failed"):
        backup_postgres.create_backup(
            "postgresql://backup-user:secret@localhost/lifelink",
            tmp_path / "private-backups",
        )

    assert list((tmp_path / "private-backups").iterdir()) == []


def test_create_backup_removes_archive_when_archive_validation_fails(tmp_path, monkeypatch):
    monkeypatch.setattr(backup_postgres.shutil, "which", lambda name: f"/usr/bin/{name}")

    def fake_run(command, *, env, check, capture_output, text):
        if Path(command[0]).name == "pg_dump":
            Path(command[command.index("--file") + 1]).write_bytes(b"not-a-valid-dump")
            return subprocess.CompletedProcess(command, 0, stdout="", stderr="")
        raise subprocess.CalledProcessError(1, command)

    monkeypatch.setattr(backup_postgres.subprocess, "run", fake_run)
    with pytest.raises(RuntimeError, match="pg_restore failed"):
        backup_postgres.create_backup(
            "postgresql://backup-user:secret@localhost/lifelink",
            tmp_path / "private-backups",
        )

    assert list((tmp_path / "private-backups").iterdir()) == []


def test_create_backup_rejects_empty_dump_and_cleans_temporary_file(tmp_path, monkeypatch):
    monkeypatch.setattr(backup_postgres.shutil, "which", lambda name: f"/usr/bin/{name}")

    def fake_run(command, *, env, check, capture_output, text):
        if Path(command[0]).name == "pg_dump":
            return subprocess.CompletedProcess(command, 0, stdout="", stderr="")
        raise AssertionError("pg_restore must not run for an empty archive")

    monkeypatch.setattr(backup_postgres.subprocess, "run", fake_run)
    with pytest.raises(RuntimeError, match="empty backup"):
        backup_postgres.create_backup(
            "postgresql://backup-user:secret@localhost/lifelink",
            tmp_path / "private-backups",
        )

    assert list((tmp_path / "private-backups").iterdir()) == []


def test_create_backup_refuses_to_overwrite_existing_timestamped_archive(tmp_path, monkeypatch):
    output_dir = tmp_path / "private-backups"
    output_dir.mkdir(mode=0o700)
    output_dir.chmod(0o700)
    monkeypatch.setattr(backup_postgres.shutil, "which", lambda name: f"/usr/bin/{name}")
    monkeypatch.setattr(backup_postgres, "datetime", type(
        "FixedDateTime",
        (),
        {"now": staticmethod(lambda tz: DateTime.fromisoformat("2026-11-30T00:00:00+00:00"))},
    ))
    archive = output_dir / "lifelink-20261130T000000Z.dump"
    archive.write_bytes(b"existing")

    with pytest.raises(backup_postgres.BackupError, match="already exists"):
        backup_postgres.create_backup(
            "postgresql://backup-user:secret@localhost/lifelink",
            output_dir,
        )

    assert archive.read_bytes() == b"existing"


def test_libpq_environment_accepts_unix_socket_host_query():
    env, database = backup_postgres.libpq_environment(
        "postgresql://backup-user@/lifelink?host=%2Ftmp%2Fpostgres-socket&port=5544"
    )

    assert database == "lifelink"
    assert env["PGHOST"] == "/tmp/postgres-socket"
    assert env["PGPORT"] == "5544"


def test_backup_cli_withholds_connection_and_path_details_on_failure(monkeypatch, tmp_path, capsys):
    import sys

    monkeypatch.setattr(
        sys, "argv", ["backup_postgres.py", "--output-dir", str(tmp_path / "private")]
    )
    monkeypatch.setenv(
        "LIFELINK_DATABASE_URL",
        "postgresql://backup-user:private-password@db.internal:5432/lifelink",
    )
    monkeypatch.delenv("DATABASE_URL", raising=False)

    def fail_backup(_database_url, _output_dir, **_kwargs):
        raise RuntimeError(
            "could not connect to postgresql://backup-user:private-password@db.internal:5432/lifelink"
            f" while writing to {tmp_path / 'private'}"
        )

    monkeypatch.setattr(backup_postgres, "create_backup", fail_backup)

    assert backup_postgres.main() == 1
    captured = capsys.readouterr()
    report = json.loads(captured.err)

    assert report == {
        "error": "backup_failed",
        "error_type": "RuntimeError",
        "message": "backup could not be completed; exception details withheld",
        "reason": None,
    }
    assert captured.out == ""
    assert "private-password" not in captured.err
    assert "db.internal" not in captured.err
    assert str(tmp_path) not in captured.err


def test_backup_cli_reports_only_explicit_safe_backup_error(monkeypatch, tmp_path, capsys):
    import sys

    monkeypatch.setattr(sys, "argv", ["backup_postgres.py", "--output-dir", str(tmp_path / "private")])
    monkeypatch.setenv("LIFELINK_DATABASE_URL", "postgresql://backup-user:secret@db.internal/lifelink")

    def fail_backup(_database_url, _output_dir, **_kwargs):
        raise backup_postgres.BackupError("pg_dump failed with exit code 2")

    monkeypatch.setattr(backup_postgres, "create_backup", fail_backup)

    assert backup_postgres.main() == 1
    report = json.loads(capsys.readouterr().err)
    assert report["reason"] == "pg_dump failed with exit code 2"
    assert "secret" not in json.dumps(report)
    assert "db.internal" not in json.dumps(report)



def test_concurrent_backups_use_independent_temporary_metadata_files(tmp_path, monkeypatch):
    output_dir = tmp_path / "private-backups"
    output_dir.mkdir(mode=0o700)
    output_dir.chmod(0o700)
    monkeypatch.setattr(backup_postgres.shutil, "which", lambda name: f"/usr/bin/{name}")
    monkeypatch.setattr(
        backup_postgres,
        "datetime",
        type(
            "FixedDateTime",
            (),
            {"now": staticmethod(lambda tz: DateTime.fromisoformat("2026-12-01T00:00:00+00:00"))},
        ),
    )
    dump_barrier = threading.Barrier(2)

    def fake_run(command, *, env, check, capture_output, text):
        if Path(command[0]).name == "pg_dump":
            Path(command[command.index("--file") + 1]).write_bytes(b"parallel backup archive")
            dump_barrier.wait(timeout=10)
        return subprocess.CompletedProcess(command, 0, stdout="validated", stderr="")

    monkeypatch.setattr(backup_postgres.subprocess, "run", fake_run)

    def create():
        try:
            return backup_postgres.create_backup(
                "postgresql://backup-user:secret@localhost/lifelink",
                output_dir,
            )
        except Exception as exc:
            return exc

    with ThreadPoolExecutor(max_workers=2) as executor:
        results = list(executor.map(lambda _index: create(), range(2)))

    successes = [result for result in results if isinstance(result, tuple)]
    failures = [result for result in results if isinstance(result, Exception)]
    assert len(successes) == 1
    assert len(failures) == 1
    assert isinstance(failures[0], (backup_postgres.BackupError, FileExistsError))
    assert len(list(output_dir.glob("*.dump"))) == 1
    assert len(list(output_dir.glob("*.sha256"))) == 1
    assert len(list(output_dir.glob("*.json"))) == 1
    assert list(output_dir.glob(".*.tmp")) == []
