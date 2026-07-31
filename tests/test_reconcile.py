"""Reconcile: the only place crate deletes on the strength of a match.

Every test here is a guard that must hold before an irreversible unlink.
The ordering test is the important one: it asserts that a failure at the
verification step leaves the playlist and the file exactly as they were.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from unittest import mock

import pytest

from crate import db, jellyfin, m3u, reconcile, tagging
from crate.config import settings


@pytest.fixture
def scenario(playlist, pool_track, candidate, monkeypatch):
    """One pool track that the user also owns, wired up and aged past the
    two-phase confirmation window unless a test says otherwise."""
    path = pool_track(video_id="v1", title="Song", artist="Artist", duration_ms=180000)
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
    m3u.regenerate(playlist)

    cand = candidate(item_id="jf1", title="Song", artist="Artist", duration_ms=180100)
    monkeypatch.setattr(jellyfin, "search_external", lambda *a, **k: [cand])

    def age_in():
        with db.get_conn() as conn:
            conn.execute(
                "UPDATE pending_deletes SET first_seen = ? WHERE video_id = 'v1'",
                ((datetime.now(timezone.utc) - timedelta(hours=30)).isoformat(),),
            )

    return {"path": path, "slug": playlist, "candidate": cand, "age_in": age_in}


class TestTwoPhaseGate:
    def test_first_sighting_is_held(self, scenario):
        plan = reconcile.preview()
        assert plan["ready_count"] == 0
        assert "awaiting confirmation" in plan["proposals"][0]["blocked_reason"]

    def test_ready_after_the_window_with_the_same_item(self, scenario):
        reconcile.preview()
        scenario["age_in"]()
        plan = reconcile.preview()
        assert plan["ready_count"] == 1

    def test_a_different_server_item_restarts_the_clock(self, scenario, candidate, monkeypatch):
        reconcile.preview()
        scenario["age_in"]()
        monkeypatch.setattr(
            jellyfin, "search_external",
            lambda *a, **k: [candidate(item_id="jf-DIFFERENT", title="Song",
                                       artist="Artist", duration_ms=180100)],
        )
        plan = reconcile.preview()
        assert plan["ready_count"] == 0, "a new server item must re-arm the confirmation delay"

    def test_apply_refuses_a_held_item(self, scenario):
        plan = reconcile.preview()
        with pytest.raises(ValueError, match="not ready"):
            reconcile.apply(plan["plan_token"], ["v1"])


class TestOwnershipProof:
    def test_refuses_a_file_without_the_marker(self, scenario):
        from mutagen.id3 import ID3

        id3 = ID3(scenario["path"])
        id3.delall("TXXX:CRATE_MANAGED")
        id3.save(scenario["path"])
        assert not tagging.is_crate_managed(scenario["path"])

        reconcile.preview()
        scenario["age_in"]()
        plan = reconcile.preview()
        assert plan["ready_count"] == 0
        assert "CRATE_MANAGED" in plan["proposals"][0]["blocked_reason"]
        assert scenario["path"].exists()

    def test_refuses_a_file_outside_the_pool(self, scenario, monkeypatch):
        outside = settings.music_root / "elsewhere.mp3"
        outside.write_bytes(scenario["path"].read_bytes())
        with db.get_conn() as conn:
            db.record_pool_track(conn, "v1", str(outside), title="Song",
                                 artist="Artist", duration_ms=180000)
        reconcile.preview()
        scenario["age_in"]()
        plan = reconcile.preview()
        assert plan["ready_count"] == 0
        assert "pool_dir" in plan["proposals"][0]["blocked_reason"]


class TestPlanToken:
    def test_stale_token_is_refused(self, scenario):
        reconcile.preview()
        scenario["age_in"]()
        reconcile.preview()
        with pytest.raises(ValueError, match="changed since"):
            reconcile.apply("0000000000000000", ["v1"])

    def test_token_changes_when_the_match_changes(self, scenario, candidate, monkeypatch):
        first = reconcile.preview()["plan_token"]
        monkeypatch.setattr(
            jellyfin, "search_external",
            lambda *a, **k: [candidate(item_id="jf-OTHER", title="Song",
                                       artist="Artist", duration_ms=180100)],
        )
        assert reconcile.preview()["plan_token"] != first


class TestCap:
    def test_refuses_more_than_the_cap(self, scenario):
        reconcile.preview()
        scenario["age_in"]()
        plan = reconcile.preview()
        too_many = ["v1"] * (reconcile.MAX_PER_APPLY + 1)
        with pytest.raises(ValueError, match="cap"):
            reconcile.apply(plan["plan_token"], too_many)


class TestVerifyBeforeDelete:
    """The ordering guarantee: nothing is unlinked until Jellyfin has been
    observed serving the replacement."""

    def _ready_plan(self, scenario):
        reconcile.preview()
        scenario["age_in"]()
        return reconcile.preview()

    def test_rollback_leaves_everything_untouched(self, scenario):
        plan = self._ready_plan(scenario)
        with mock.patch.object(
            reconcile, "_verify_playlists_resolve", return_value=(False, "timed out")
        ):
            result = reconcile.apply(plan["plan_token"], ["v1"])

        assert result["applied"] == []
        assert len(result["failed"]) == 1
        assert scenario["path"].exists(), "file was deleted despite failed verification"

        with db.get_conn() as conn:
            rows = db.playlist_items_for(conn, scenario["slug"])
            assert [r["source"] for r in rows] == ["pool"]
            assert db.get_pool_track(conn, "v1") is not None
        assert m3u.read_entries(scenario["slug"])[0].startswith("../pool/")

    def test_success_deletes_only_after_confirmation(self, scenario):
        plan = self._ready_plan(scenario)
        calls = []

        def verify(slugs, item_id):
            calls.append(("verify", scenario["path"].exists()))
            return True, "confirmed"

        with mock.patch.object(reconcile, "_verify_playlists_resolve", side_effect=verify):
            result = reconcile.apply(plan["plan_token"], ["v1"])

        assert result["applied"] == ["v1"]
        # The file must still have existed at verification time.
        assert calls == [("verify", True)]
        assert not scenario["path"].exists()

        with db.get_conn() as conn:
            rows = db.playlist_items_for(conn, scenario["slug"])
            assert [r["source"] for r in rows] == ["external"]
            assert db.get_pool_track(conn, "v1") is None
            assert db.get_pending_delete(conn, "v1") is None
        assert m3u.read_entries(scenario["slug"]) == [scenario["candidate"].server_path]

    def test_m3u_rewrite_failure_rolls_back_before_touching_jellyfin(self, scenario, monkeypatch):
        plan = self._ready_plan(scenario)
        monkeypatch.setattr(m3u, "read_entries", lambda slug: ["something-else"])
        verify = mock.Mock()
        monkeypatch.setattr(reconcile, "_verify_playlists_resolve", verify)

        result = reconcile.apply(plan["plan_token"], ["v1"])

        assert result["applied"] == []
        verify.assert_not_called(), "should not have asked Jellyfin after a bad local rewrite"
        assert scenario["path"].exists()


class TestReconcileIsNeverAutomatic:
    def test_sync_path_does_not_import_reconcile(self):
        """Invariant 3. v0.2 deleted a playlist unattended at 03:00."""
        import pathlib

        root = pathlib.Path(__file__).resolve().parents[1] / "crate"
        for module in ("scheduler.py", "jobs.py", "core.py"):
            source = (root / module).read_text()
            assert "import reconcile" not in source, f"{module} must not import reconcile"
            assert "from .reconcile" not in source, f"{module} must not import reconcile"
