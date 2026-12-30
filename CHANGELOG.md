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

### Added

- **Time-shift for live radio** — Pausing most stations keeps up to 2 minutes of
  audio. Press Play, or finish a call, and it carries on from where you
  paused; Jump to Live returns to the broadcast. The mini player, car and
  notification show "Paused · 0:45 saved". New "Save audio when paused"
  setting in Advanced, on by default (#62, #86, #137, #176).
- **Sleep timer for everything** — One sleep timer for radio, music,
  audiobooks and podcasts replaces the audiobook-only one, and can stop at
  the end of the track, chapter or episode. Sound fades out over 10 seconds,
  and a moon in the mini player shows a timer is on (#71).
- **On Reconnect** — A new setting (off by default) picks what plays when
  Android Auto connects: nothing, the last thing played, or a chosen
  station. It never interrupts something already playing (#75, #147, #148).
- **Shuffle and repeat on music Now Playing** — Shuffle and Repeat
  (Off / All / One) on the in-app player, kept in sync with the notification
  and Android Auto buttons (#57).
- **Listening timer on music Now Playing** — The session timer now shows for
  library tracks too. For radio it resets only when you change channel (#59).
- **Navidrome stars on albums, artists and playlist tracks** — Star from the
  album header, artist page and playlist rows; search results show starred
  markers, and changes show straight away on other screens (#58, #63).
- **Internet radio song titles** — Icecast/Shoutcast stations that send
  "Artist - Title" now show it in the mini player, Now Playing, the
  notification, the lock screen and Android Auto, and keep it after Back to
  Live or resume (#200, #216).
- **Program Guide from Live** — Long-press a channel in Live for
  **Program Guide** and **Add to M3U** (#66).
- **Failed-account banner** — When some accounts load and others don't, Live
  lists each failed account with a **Retry** button. A failed account is
  retried once automatically, and the other accounts' channels show right
  away (#201, #210).
- **Android Auto Downloads** — A Downloads list in Android Auto that works
  with no network, labelled by account and showing saved covers offline
  (#182, #143, #188).
- **Reorder custom playlists** — Move groups up or down from their menu, and
  drag entries within a group (#206).
- **Widget artwork** — The home-screen widget shows the channel logo, book or
  episode cover, or song cover (#212).
- **Custom-only groups in Group Management** — Groups made only of custom
  playlist channels now appear there (with no Hide option) (#186).
- **Start over with accounts only** — If saved accounts can never be read
  again, the Accounts screen offers to start fresh. Favorites, saved songs,
  playlists, settings and downloads are kept (#166).
- **Confirmations and warnings** — Deleting a custom playlist or group now
  asks first, and **Share as M3U** warns before sharing a file that contains
  your logins (#191, #168).

### Changed

- **Leaving the car stops playback** — Radio, music, books and episodes all
  stop when Android Auto disconnects, with your book place saved first. The
  startup channel plays only when Android Auto connects (#170).
- **Phone calls** — Anything you choose during a call is selected and starts
  when the call ends; nothing starts playing during a call (#180, #160, #171).
- **Audio interruptions match iOS** — Unplugging headphones or losing
  Bluetooth pauses everything. Another app taking the audio for good leaves
  your book, episode or song paused at its place instead of closing it
  (#73, #172).
- **Buffer setting** — Now 2–15 seconds (default 5), applied from the next
  station start instead of restarting the one playing (#169, #73).
- **Station connection** — Connection retries and error messages match iOS,
  e.g. "Unable to connect — check your network connection." and
  "Authentication failed — check your provider credentials." (#199).
- **Accounts checked on save** — M3U and Xtream accounts are checked when you
  save them; if no channels load, nothing is saved and your input stays.
  Xtream accounts with a status such as Trial are accepted, and switched-off
  accounts are no longer fetched (#68, #72, #209).
- **http:// warning** — Xtream, Navidrome and Audiobookshelf all show the same
  warning for an unencrypted server address, with clearer wording (#60, #61).
- **Live list order and grouping** — New installs sort by Provider Order;
  A–Z ignores case and accents, and Natural sorts numbers properly. By
  Provider and By Source grouping, same-name groups and custom-only groups
  now behave as on iOS. Expanded groups are no longer remembered across
  restarts, only for the session (#204, #196, #193, #69).
- **Favorites in hidden groups** — They leave the Favorites list while the
  group is hidden and come back when it's shown (#207).
- **Android Auto lists** — The root shows Favorites, then groups, then
  playlists, with clearer empty-state messages; search only finds channels in
  visible groups; the heart button shows only when a song is known
  (#207, #179, #209).
- **M3U import** — Channel names come from the text after the last comma,
  `#EXTGRP` sets the group, rtsp/rtmp/mms streams are accepted, and channels
  with unusual characters in their address are no longer dropped (#202, #64).
- **Audiobook and podcast progress display** — An item counts as finished
  within 10 seconds of the end. Book rows show a progress bar or "Finished",
  and the lock screen shows chapter, author and book (#203).
- **Downloads per account** — Each Audiobookshelf account keeps its own copy
  of a downloaded book or episode. Older downloads go to your account when
  you have only one, and the Storage screen shows which account each belongs
  to (#121, #126, #173, #177, #188).
- **Offline music** — Offline mode is browse-only for music, as on iOS:
  streamed tracks still get cover art and scrobbles. The setting's text now
  explains this (#156, #169).
- **Shared links** — Streams shared into the app are named by the text around
  the link, else by the host, and never by a login. Only the host is shown on
  screen. With no link, a hint explains what to share (#106, #132, #175, #117).
- **Data export and Delete All My Data** — Export My Data no longer contains
  logins or server addresses, and says which part failed if data can't be
  read. Delete All My Data now also removes all downloads (#82, #91, #116,
  #159, #162, #164, #87, #113).
- **Favorites survive account edits** — Favorites are stored by account and
  channel, so changing a password or a provider renaming a channel no longer
  loses them, and favorites of a removed account return when it's added back
  (#124, #128, #131, #152, #178, #183, #192, #218).
- **Privacy** — Logins no longer appear in custom playlist rows, entry names,
  the widget, covers handed to the system, logs or crash reports. Only
  trusted apps (system, Bluetooth, Android Auto, Assistant, Wear OS and
  similar) can control playback. Unsent book progress and logs stay out of
  backups and device transfer (#79–#81, #96, #102, #112, #115, #125, #127,
  #129, #130, #136, #149, #163, #194).
- **TalkBack** — Clearer names and values for buttons, switches, seek bar,
  Up Next and Settings, Move Up / Move Down actions for reordering, and
  stream addresses are no longer read aloud (#67, #77).
- **Wording matches iOS** — Account Ready dialog, Favorite Group header star
  and menu, Custom M3Us title, and Live / Custom M3Us empty states (#198).

### Fixed

- **Next and previous** work in every Live grouping mode, after tuning from
  the Guide, during a search and in Android Auto, and wrap around at the ends
  (#66, #68, #72, #75).
- **Program guide** — Accounts sharing a guide ID no longer overwrite each
  other, tuning an Xtream channel keeps the day's schedule, bad short-guide
  data can't hide the rest of the day, titles with quotes or `%` are no
  longer garbled, and a failed refresh keeps the last good guide
  (#65, #66, #68, #69, #70, #78, #89, #146).
- **Hiding groups** — Hide Group while viewing by account or source no longer
  hides everything, and Live explains when every group is hidden (#70).
- **Audiobooks open reliably** — Books no longer fail with "Unknown error",
  reopen after an expired sign-in, keep their place on a lost connection
  ("The connection was lost. Press Play to go on from here."), and stay
  paused with a message when they can't open (#76, #92, #95, #101, #134,
  #174, #189, #190).
- **Audiobook places** — Your listening place is no longer set back or lost
  when switching books, editing an account, listening offline, downloading,
  or using several devices or accounts; a finish marked on another device is
  kept (#83, #84, #88, #93, #94, #97, #98, #100, #103, #105, #108, #110,
  #145, #157, #158, #161, #195, #197, #205, #208, #211, #213, #215).
- **Seeking a paused book** into another file keeps it paused, and Play works
  after seeking while paused (#90, #71).
- **Podcasts offline** — A downloaded episode moves on to the next one, and
  playback stops at once with a message when the next item isn't downloaded
  (#185, #184, #187).
- **Failed tracks** — A music track or audiobook file that fails now stops
  with an error instead of sitting in Buffering (#153, #155).
- **Navidrome playlist edits** — Errors are shown instead of looking like
  success, and the wrong song is never removed on Navidrome 0.64 and older
  (#104, #107, #111, #123, #181).
- **Custom playlist saves** — A failed save no longer looks saved, and dialogs
  keep what you typed (#91, #117, #139, #140, #141, #142).
- **Android Auto** — Lists refresh while open, a tap never plays another
  account's channel or resumes something paused by mistake, books play from
  the account they were listed under, and a removed account says "This
  account was removed." (#72, #120, #122, #134, #171).
- **Widget** — Shows the song, chapter or episode instead of "Not Playing",
  shows Pause while a station connects, and can no longer crash launch
  (#72, #167, #135, #138).
- **Accounts never lost** — Saved accounts that can't be read are no longer
  treated as empty, and a failed save keeps the form open (#74).
- **Covers** — One bad server reply no longer hides a cover for good (#85).
- **Chromecast** — A paused receiver now stays paused after a Wi-Fi blip, and a
  sleep-timer pause reaches the receiver (#219, #220).
- **Account switch** — Books and Podcasts follow a switch of Audiobookshelf
  account instead of showing the old account's items (#221).
- **Downloads** — "Delete Episode After Played" only removes your own
  account's copy, and deleting all downloads leaves no stray partial file
  (#118, #165, #150).
- Channel names like "24.7 News" keep their full name, and deleting an
  account removes its starred groups (#214).

---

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
