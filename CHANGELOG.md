# Changelog

All notable changes to Adagio Stream for Android are documented in this file.

Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## Releases

Play Store builds are tagged `v1.0.<versionCode>` on the commit that bumps
`versionCode` in `app/build.gradle.kts`. Always bump `versionCode` before
tagging — Play Store rejects duplicate version codes. The CI/CD workflow
publishes the signed AAB automatically when a `v*` tag is pushed.

---

## [Unreleased]

## [1.0.158] — 2026-12-18

### Added

- **Explicit SiriusXM channel groups** — Choose exact raw channel-group names
  under Settings → Playback → Live Data to control which channels may use
  SiriusXM now-playing services. Selection is device-local, searchable, and
  independent of group visibility or display grouping; unavailable selected
  names remain removable. Existing installs migrate the legacy SiriusXM group
  matches once after a complete inventory, while new installs start with none.

- **Audiobookshelf support** — Connect an Audiobookshelf server as a new
  account type, with username/password or OpenID (SSO) sign-in. Browse your
  book libraries with a Continue Listening shelf, and play with full
  multi-file timeline support: chapter navigation, variable speed, resume
  from your server position, and progress that syncs back to the server
  (queued and flushed when offline). Download books for offline listening,
  and browse and resume them from **Android Auto** — one "Audiobooks" node
  with per-library grouping (or a flat list for a single library), showing
  each book's author and progress ("Finished" / "N% listened") with cover
  art. (iOS parity: Audiobookshelf E1–E4.)

- **Podcasts (Audiobookshelf)** — Browse your Audiobookshelf podcast libraries
  by show or by recent episodes, with each episode's publish date, duration,
  and an unplayed/in-progress/played badge hydrated from your server progress.
  Play episodes with auto-play-next when one ends — choose Stop, Next Unplayed,
  or Sort Order, plus a Newest/Oldest display order — with per-episode progress
  synced back to the server (queued and flushed when offline). Download episodes
  for offline listening, with optional auto-delete of finished downloads. Browse
  and play podcasts from **Android Auto** — a "Podcasts" node (shown when you
  have a podcast library) with per-library grouping, show list, and episode
  list, where tapping an episode plays it with whole-show auto-play-next just
  like on your phone. (iOS parity: Audiobookshelf podcasts E1–E5.)

- **Consolidated Custom M3Us tab** — The My M3Us tab now matches iOS: an
  "M3U Accounts" section lists your M3U provider accounts above your custom
  playlists, with tap-to-edit and delete (with confirmation) right from the
  tab. Custom playlists can now be reordered via **Move Up / Move Down** in
  each playlist's menu. The empty state only shows when you have neither
  playlists nor M3U accounts. Adding new M3U accounts remains in
  Settings → Accounts.

- **Collapsible channel groups** — Channel-list groups (including the
  Favorites section, which renders first) collapse and expand with a tap on
  the header, all collapsed by default. Expanded groups are remembered
  across restarts, searching temporarily opens every matching group, and a
  new overflow menu offers **Expand All** / **Collapse All**. (iOS parity:
  beads_mobilemusic-ll2.)

- **StellarTunerLog metadata source** — A second SiriusXM now-playing
  metadata service alongside xmplaylist.com, selectable in Settings and now
  the default. Ads, promos, and filler cuts are hidden automatically, and
  switching sources re-matches your channels and resumes the one you're
  listening to.
- **Now Playing refresh interval** — Choose how often SiriusXM song info
  refreshes for the tuned channel (10–45 seconds, default 30).
- **Prefer Live Scores** — When a channel is carrying a live game, show the
  score instead of song metadata on Now Playing, the lock screen, and
  Android Auto. On by default; toggle in Settings.

- **Navidrome / Subsonic server support (foundation)** — Add a Navidrome
  (or any Subsonic-compatible) music server as a new account type alongside
  existing M3U and Xtream Codes providers. Enter your server URL, username,
  and password, then tap **Test Connection** to verify the server is
  reachable and your credentials are accepted before saving. Full music
  library browsing and playback are in progress.

### Fixed

- **SiriusXM metadata surviving a bad launch** — If the station catalog
  fetch failed once at app launch (flaky network, captive portal), SiriusXM
  song info stayed dead for the whole session. The fetch now retries with
  backoff and attaches metadata to the playing channel as soon as it
  succeeds.
- Track titles can no longer show the stream file name (e.g. "20998.ts").
- Program guide for channels from a second (or later) Xtream Codes account
  no longer queries the first account's server (beads_adagio-98h, #55).
- Time-shift and Chromecast now use the resolved stream for .m3u/.pls
  playlist stations instead of the playlist URL, and M3U channels sharing a
  tvg-id no longer highlight as the same channel (beads_adagio-4f3,
  beads_adagio-hid, #51).
- Audiobooks show the correct chapter after seeking to a chapter start, and
  a pending sleep-timer pause can no longer pause a different book
  (beads_adagio-93r, beads_adagio-ir7.15.6, #52).
- Navidrome downloads show the real album title instead of the artist name,
  and artist/album screens in Offline Mode show downloaded content instead of
  spinning forever (beads_adagio-44g, beads_adagio-qz2, #53).
- Cancelled Audiobookshelf downloads no longer leave orphaned files, and
  deleting an Audiobookshelf account now removes its downloads instead of
  leaving them queued forever. Deleting any account now asks for
  confirmation (beads_adagio-8no, beads_adagio-295, #54).

---

## [1.0.119] — 2026-05-28

Initial Play Store release series. M3U playlist and Xtream Codes IPTV
providers, Android Auto, Chromecast, time-shift buffer, EPG, SiriusXM
metadata, ESPN live scores, favorites, custom playlists, home screen widget,
share intent, GDPR privacy controls.
