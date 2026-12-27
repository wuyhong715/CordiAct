"""Only temporary homes and databases. Compare journal modes, metadata and CLI reports."""
import json
import sqlite3
import unittest
import uuid

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api
from rollouts import check_ordinals, read, response, seed, write


def report(api, which, *options, success=True):
    result = api.run(which, "migrate-rollouts", "--json", *options, check=success)
    if not success:
        assert result.returncode == 1, result.stderr
    return json.loads(result.stdout)["outcomes"]


def legacy(api):
    path, tid = seed(api, REFERENCE)
    rows = read(path)
    rows[0]["payload"]["history_mode"] = "legacy"
    for row in rows:
        row.pop("ordinal")
    write(path, rows)
    return path, tid


def old_port(api):
    path, tid = seed(api, BIN)
    rows = read(path)
    header = rows[0]["payload"]
    for key in ["cli_version", "account_scoped", "history_mode", "runtime_workspace_roots", "thread_source"]:
        header.pop(key, None)
    turn, original = rows[1:3]
    reply = next(r for r in rows if r["payload"].get("role") == "assistant")
    done = next(r for r in rows if r["payload"].get("type") == "task_complete")
    rows = [rows[0], original, turn, reply, done]
    for row in rows:
        row.pop("ordinal")
        row.pop("metadata", None)
    write(path, rows)
    return path, tid


def nfs(which):
    with Api(response) as api:
        db = api.codex / "state_5.sqlite"
        conn = sqlite3.connect(db)
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("CREATE TABLE marker(value)")
            conn.execute("INSERT INTO marker VALUES ('migrated')")
            conn.commit()
        finally:
            conn.close()
        db.chmod(0o640)
        before = db.read_bytes()
        command = ("migrate-nfs-db", "--staging-dir", str(api.tmp))
        for text in ["", "no\n"]:
            cancelled = api.run(which, *command, input=text, check=False)
            assert cancelled.returncode == 1 and "Migration cancelled" in cancelled.stderr
            assert before == db.read_bytes() and not list(api.codex.glob("*migration_backup"))
        result = api.run(which, *command, input="Yes\n")
        assert "files have permissions other than 0600" in result.stderr
        assert "WARNING: This operation is unsafe under concurrency." in result.stderr
        again = api.run(which, *command, input="y\n")
        assert "Already in DELETE mode" in again.stdout
        backup = api.codex / "state_5.sqlite_wal_migration_backup"
        assert (backup / db.name).is_file()
        assert backup.stat().st_mode & 0o077 == 0
        assert db.stat().st_mode & 0o777 == 0o640
        conn = sqlite3.connect(db)
        try:
            assert conn.execute("PRAGMA journal_mode").fetchone()[0] == "delete"
            assert conn.execute("SELECT * FROM marker").fetchall() == [("migrated",)]
        finally:
            conn.close()
        return [r.stdout.replace(str(api.codex), "HOME") for r in (result, again)]


class Migrations(unittest.TestCase):
    def test_dry_run_repeated_thread_filters_verbose_and_apply(self):
        with Api(response) as api:
            path, tid = legacy(api)
            with Editor(api) as e:
                e.initialize()
                second = e.start()
                e.turn(second, "two")
                e.complete()
                third = e.start()
                e.turn(third, "three")
                e.complete()
            original = path.read_bytes()
            args = ("--thread", tid, "--thread="+second, "--max-mib-per-second", "3")
            reference = report(api, REFERENCE, *args)
            self.assertEqual(sorted(r["status"] for r in reference), ["already_paginated", "eligible"])
            self.assertEqual(report(api, BIN, *args), reference)
            self.assertEqual(path.read_bytes(), original)
            self.assertEqual(report(api, BIN, "--thread", str(uuid.uuid4())), [])
            self.assertEqual(path.read_bytes(), original)
            for which in [BIN, REFERENCE]:
                human = api.run(which, "migrate-rollouts", "--verbose", *args)
                self.assertIn("Scanned 2 rollout(s): 1 eligible, 1 already paginated", human.stdout)
                self.assertIn("eligible\t"+tid, human.stdout)
                self.assertIn("already paginated\t"+second, human.stdout)
                self.assertNotIn(third, human.stdout)
                self.assertIn("Scanning local rollouts...", human.stderr)
            migrated = report(api, BIN, "--apply", "--thread", tid, "--max-mib-per-second", "2")
            self.assertEqual([r["status"] for r in migrated], ["migrated"])
            self.assertGreater(migrated[0]["bytes_processed"], 0)
            check_ordinals(path)
            self.assertTrue((api.codex / "thread_history_1.sqlite").exists())
            self.assertEqual(report(api, REFERENCE, "--thread", tid)[0]["status"], "already_paginated")
            scanned = api.run(BIN, "migrate-rollouts", "--apply", "--thread", tid)
            self.assertIn("Disk used for thread storage:", scanned.stdout)
            self.assertIn("0 migrated, 1 already paginated", scanned.stdout)
            with Editor(api, REFERENCE) as e:
                e.initialize()
                turn = e.call("thread/resume", threadId=tid)["thread"]["turns"][0]
                self.assertEqual(turn["items"][0]["content"][0]["text"], "first")

    def test_empty_and_malformed_logs_do_not_change(self):
        with Api(response) as api:
            path, tid = seed(api, BIN)
            path.write_bytes(b"")
            self.assertEqual(report(api, BIN), report(api, REFERENCE))
            self.assertEqual(report(api, BIN)[0]["status"], "skipped_empty")
            path.write_bytes(b'{"type":"session_meta","payload":{}}\n')
            self.assertEqual(report(api, BIN, success=False), report(api, REFERENCE, success=False))
            self.assertEqual(report(api, BIN, "--apply", success=False)[0]["status"], "failed")
            self.assertEqual(path.read_bytes(), b'{"type":"session_meta","payload":{}}\n')

    def test_pre_port_history_converts_under_lock_once_with_original_backup(self):
        with Api(response) as api:
            path, tid = old_port(api)
            before = path.read_bytes()
            self.assertEqual(report(api, BIN)[0]["status"], "eligible")
            self.assertEqual(path.read_bytes(), before)
            self.assertEqual(report(api, BIN, "--apply")[0]["status"], "migrated")
            backup, = path.parent.glob(".legacy-*.bak")
            self.assertEqual(backup.read_bytes(), before)
            check_ordinals(path)
            self.assertEqual(report(api, BIN, "--apply")[0]["status"], "already_paginated")
            self.assertEqual(len(list(path.parent.glob(".legacy-*.bak"))), 1)
            with Editor(api, REFERENCE) as e:
                e.initialize()
                saved = e.call("thread/resume", threadId=tid)["thread"]
                self.assertEqual([r["type"] for r in saved["turns"][0]["items"]], ["userMessage","agentMessage"])

    def test_torn_old_tail_is_not_silently_removed_by_migration(self):
        with Api(response) as api:
            path, _ = old_port(api)
            original = path.read_bytes()+b'{"type":'
            path.write_bytes(original)
            self.assertEqual(report(api, BIN, "--apply", success=False)[0]["status"], "failed")
            self.assertEqual(path.read_bytes(), original)
            self.assertFalse(list(path.parent.glob(".legacy-*")))

    def test_nfs_confirmation_backups_and_modes(self):
        self.assertEqual(nfs(BIN), nfs(REFERENCE))

    def test_nfs_missing_home_and_custom_logs(self):
        with Api(response) as api:
            dest = api.tmp / "db"
            args = ("migrate-nfs-db", "-c", 'sqlite_home="'+str(dest)+'"', "-c", 'log_dir="special"')
            for binary in [BIN, REFERENCE]:
                self.assertEqual(api.run(binary, *args).stdout, "No databases found.\n")
            self.assertFalse(dest.exists())
            dest.mkdir(mode=0o700)
            for binary in [BIN, REFERENCE]:
                result = api.run(binary, *args, input="y\n")
                self.assertEqual(result.stdout, "Skipped logs database: log_dir is configured.\nNo databases found.\n")

    def test_parameter_errors_match_exit_code(self):
        with Api(response) as api:
            for args in [("--thread", "bad"), ("--max-mib-per-second", "0"),
                         ("--max-mib-per-second", "18446744073709551616"), ("somewhere",)]:
                for binary in [BIN, REFERENCE]:
                    result = api.run(binary, "migrate-rollouts", *args, check=False)
                    self.assertEqual(result.returncode, 2, args)


if __name__ == "__main__":
    unittest.main(verbosity=2)
