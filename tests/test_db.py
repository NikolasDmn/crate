from __future__ import annotations

import sqlite3
import threading

from crate import db
from crate.config import settings


def test_a_new_database_can_be_opened_while_another_connection_writes(tmp_path, monkeypatch):
    """SQLite refuses the switch to WAL at once when the database is busy."""
    monkeypatch.setattr(settings, "music_root", tmp_path / "music")
    settings.ensure_dirs()
    busy = sqlite3.connect(settings.db_path, isolation_level=None, check_same_thread=False)
    busy.execute("CREATE TABLE t (x)")
    busy.execute("BEGIN IMMEDIATE")
    done = threading.Timer(0.3, lambda: busy.execute("COMMIT"))
    done.start()
    try:
        with db.get_conn() as conn:
            assert conn.execute("PRAGMA journal_mode").fetchone()[0] == "wal"
    finally:
        done.join()
        busy.close()
