"""Reconcile: the only place crate deletes on the strength of a match.

Every test here is a guard that must hold before an irreversible unlink.
The ordering test is the important one: it asserts that a failure at the
verification step leaves the playlist and the file exactly as they were.
"""

from __future__ import annotations

from unittest import mock

import pytest

from crate import db, jellyfin, m3u, media, reconcile, tagging
from crate.config import settings


@pytest.fixture
def scenario(playlist, pool_track, candidate, monkeypatch):
    """One pool track the user also owns, wired up and immediately
    actionable."""
    path = pool_track(video_id="v1", title="Song", artist="Artist", duration_ms=180000)
    with db.get_conn() as conn:
        db.replace_playlist_items(conn, playlist, [{"source": "pool", "video_id": "v1"}])
    m3u.regenerate(playlist)

    cand = candidate(item_id="jf1", title="Song", artist="Artist", duration_ms=180100)
    monkeypatch.setattr(media, "search_external", lambda *a, **k: [cand])

    return {"path": path, "slug": playlist, "candidate": cand}


class TestReadiness:
    """No confirmation delay and no per-run cap: reconcile is an explicit,
    reviewed action, so what gates a delete is ownership and the Jellyfin
    round-trip, not the passage of time."""

    def test_a_match_is_immediately_actionable(self, scenario):
        plan = reconcile.preview()
        assert plan["ready_count"] == 1
        assert plan["proposals"][0]["blocked_reason"] is None

    def test_no_cap_on_how_many_may_be_applied(self, scenario, pool_track, candidate, monkeypatch):
        for i in range(2, 7):
            pool_track(video_id=f"v{i}", title=f"Song{i}", artist="Artist", duration_ms=180000)
        monkeypatch.setattr(
            media, "search_external",
            lambda title, limit=25: [candidate(item_id=f"jf-{title}", title=title,
                                               artist="Artist", duration_ms=180000)],
        )
        plan = reconcile.preview()
        assert plan["ready_count"] == 6
        with mock.patch.object(reconcile, "_verify_playlists_resolve",
                               return_value=(True, "confirmed")):
            result = reconcile.apply(plan["plan_token"], [p["video_id"] for p in plan["proposals"]])
        assert len(result["applied"]) == 6


class TestOwnershipProof:
    def test_refuses_a_file_without_the_marker(self, scenario):
        from mutagen.id3 import ID3

        id3 = ID3(scenario["path"])
        id3.delall("TXXX:CRATE_MANAGED")
        id3.save(scenario["path"])
        assert not tagging.is_crate_managed(scenario["path"])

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
        plan = reconcile.preview()
        assert plan["ready_count"] == 0
        assert "pool_dir" in plan["proposals"][0]["blocked_reason"]


class TestPlanToken:
    def test_stale_token_is_refused(self, scenario):
        reconcile.preview()
        with pytest.raises(ValueError, match="changed since"):
            reconcile.apply("0000000000000000", ["v1"])

    def test_token_changes_when_the_match_changes(self, scenario, candidate, monkeypatch):
        first = reconcile.preview()["plan_token"]
        monkeypatch.setattr(
            media, "search_external",
            lambda *a, **k: [candidate(item_id="jf-OTHER", title="Song",
                                       artist="Artist", duration_ms=180100)],
        )
        assert reconcile.preview()["plan_token"] != first


class TestVerifyBeforeDelete:
    """The ordering guarantee: nothing is unlinked until Jellyfin has been
    observed serving the replacement."""

    def _ready_plan(self, scenario):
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


class TestVerificationIsNamespaceIndependent:
    """crate and the media server see the same files at different paths
    (/data/music-misc vs /media/music-misc). Verification once compared
    them directly, which never matched, so every apply polled until it
    timed out and rolled back -- with the playlist already repointed."""

    def test_playlist_is_found_by_filename_not_full_path(self, music_root, monkeypatch):
        import httpx

        from crate.config import settings

        monkeypatch.setattr(settings, "jellyfin_url", "http://jf.example")
        monkeypatch.setattr(settings, "jellyfin_api_key", "k")
        monkeypatch.setattr(settings, "jellyfin_user_id", "u")
        monkeypatch.setattr(settings, "jellyfin_native_playlists", False)

        # The server reports its OWN namespace, which differs from crate's.
        def handler(request):
            return httpx.Response(
                200,
                json={"Items": [
                    {"Id": "pl-1", "Path": "/media/music-misc/playlists/roadtrip.m3u"},
                    {"Id": "pl-2", "Path": "/media/music-misc/playlists/other.m3u"},
                ]},
            )

        transport = httpx.MockTransport(handler)
        real = httpx.Client
        monkeypatch.setattr(
            httpx, "Client", lambda *a, **kw: real(*a, **{**kw, "transport": transport})
        )

        assert str(settings.m3u_path("roadtrip")).startswith(str(music_root))
        assert jellyfin.find_playlist_for_slug("roadtrip") == "pl-1"
        assert jellyfin.find_playlist_for_slug("other") == "pl-2"
        assert jellyfin.find_playlist_for_slug("missing") is None

    def test_rollback_tells_the_server_too(self, scenario, monkeypatch):
        """Restoring the m3u on disk isn't enough -- Jellyfin keeps serving
        what it last indexed."""
        scans = []
        monkeypatch.setattr(media, "trigger_scan", lambda: scans.append(1))

        plan = reconcile.preview()
        with mock.patch.object(
            reconcile, "_verify_playlists_resolve", return_value=(False, "timed out")
        ):
            reconcile.apply(plan["plan_token"], ["v1"])

        assert scans, "rollback left the server showing the backed-out replacement"
        assert scenario["path"].exists()
