# Personal accounts: design

One shared library and download pool. Each person has their own playlists.

## Modes (`AUTH_MODE`)

| Mode | Who you are |
|---|---|
| `off` (default) | No accounts. Crate behaves as before. |
| `server` | You sign in with your Jellyfin or Navidrome name and password. |
| `proxy` | A trusted reverse proxy (Authentik and the like) names you in a header. |

`proxy` mode reads the header only when the TCP peer is inside
`AUTH_TRUSTED_PROXIES`, and crate refuses to start if that list is empty. The
name must match a user on the media server. Uvicorn runs without proxy-header
rewriting, so the peer address cannot be forged with `X-Forwarded-For`.

## What is stored

No passwords and no media-server tokens. A password is passed to the media
server once, and the Jellyfin token it returns is used to make that person's
old crate playlists private and then logged out. Crate keeps a `users` table
(id, name, admin flag) and sessions as SHA-256 of a random cookie value.

## Ownership

`playlists.owner` is the media-server user id. Empty means the server owner
(`JELLYFIN_USER_ID`, or `NAVIDROME_USERNAME`), so existing playlists migrate
without rewriting anything and turning accounts off again is safe. The state
database is copied aside before the schema change. The key becomes
(owner, YouTube id), so two people can import the same playlist. Slugs stay
unique across everyone.

Every request that names a playlist, job or event checks ownership on the
server; another person's playlist answers 404. Reconcile, fingerprinting,
library scans and FLAC upgrades are for admins and the server owner.

## Deletion

A file is deleted only if no crate playlist of any person holds it, and it is
on no other playlist of any media-server user.

## Jellyfin

The API key can create a private playlist for a user (`IsPublic: false`, which
otherwise defaults to true), add to it and remove from it. It cannot change the
visibility of an existing playlist, so old ones are made private at the owner's
first sign-in in `server` mode; in `proxy` mode the owner unticks public access
in Jellyfin once. Privacy needs native playlists: `.m3u` playlists are visible
to everyone, so accounts require `JELLYFIN_NATIVE_PLAYLISTS=true`. Admins on
Jellyfin itself are outside crate's control.

## Navidrome

Crate keeps writing `.m3u` files. Navidrome imports them as the admin's, and
crate then hands each one to its owner through the admin API (`ownerId`,
`public: false`), which a rescan preserves. Playlists are matched by file path,
not by name. Navidrome admins can still see every playlist.

## Not included

Separate libraries or quotas per person, sharing a playlist with someone,
per-person scrobbling or daily mixes (those stay with the server owner).
