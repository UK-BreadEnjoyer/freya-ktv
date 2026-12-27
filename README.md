# Freya KTV
Personal sideload karaoke host for Cameron phone/tablet. Not public, not Play.
Import own audio/video catalogue, QR local-network guest queue, lyrics cache, pinyin/Jyutping/romaji.

## 1.1 — YouTube
- Search YouTube in-app (host + QR guest page) with no API key: the LAN
  server proxies metadata search via public Invidious/Piped instances
  (`GET /api/ytsearch`), with direct-instance fallback in the page and an
  optional YouTube Data API key (host only, stored on-device) tried first.
  Paste-a-link and "Open search on YouTube" always work if search is down.
- Playback is the official YouTube IFrame embed only — stream, no
  download/rip. `yt-embed.html` is served by the LAN server so the player
  gets a real http origin; it reports time/state to the host page, so the
  lyrics/pinyin/Jyutping overlay and line/word highlight follow embed time.
- Mixed queue: uploaded files and YouTube songs play sequentially; guests
  can add either. Embed-blocked videos (101/150) toast and auto-skip.
- Brave: the WebView cannot use Brave's ad-blocking, so ads may show in
  the embed (noted in-app). "Open in Brave" buttons open youtube.com in
  com.brave.browser (fallback: default browser); queue/lyrics don't follow.
- Vocal cut / key change apply to uploaded files only, not streams.

Build: local Gradle binary + recipe in ~/workspace/study-tool-apk/BUILD-NOTES.md
(GRADLE_OPTS must match org.gradle.jvmargs in android/gradle.properties).
Tests: `node web/test.mjs`.
APK: ~/workspace/your_files/ktv-host-1.1.apk (versionCode 2, same signer as 1.0).

## 1.2 — Updates from private GitHub repo (historical; superseded by 1.4)
Repo: UK-BreadEnjoyer/ktv-host (private). App checks
`GET /repos/UK-BreadEnjoyer/ktv-host/releases/latest`.
Private repos need auth and no token is embedded in the APK. Cameron pastes a
fine-grained token (only this repo, Contents read-only) in App updates panel;
stored only on device (localStorage). Optional public fallback repo
(owner/repo) checked without token if private check fails.
Release process: build APK, create GitHub release tag vX.Y with APK asset.

## 1.3 — YouTube paste-link fix
Pasted/guest links fetch real title/artist via YouTube oEmbed (noembed
fallback) before storing/lyric-searching; 《》 titles parsed (e.g.
薛之謙 Joker Xue《肆無忌憚》 -> 肆無忌憚). Placeholder "YouTube song"
entries from <=1.2 are repaired and lyric cache unpoisoned. Embed fallback
chain: IFrame youtube.com -> youtube-nocookie -> plain embed iframe
(referrerpolicy strict-origin-when-cross-origin, widget_referrer, origin);
WebView third-party cookies enabled. Error: tap play retries, queue
auto-skips after 5s. APK: ~/workspace/your_files/ktv-host-1.3.apk (vc4).
Player UI 1.3: no progress bar; big transparent centre -10/play/+10,
bottom big transparent QR/queue/lyrics/next/settings/exit icons,
sliders (vocal/speed/key/volume/offset) in professional settings side
panel, queue side panel.

## 1.4 — Renamed to Freya KTV
Renamed from KTV Host to Freya KTV everywhere user-visible (launcher label,
host page, QR guest page). Package stays `com.cameron.ktvhost` (and internal
storage/bridge names are unchanged), so 1.4 installs in place over 1.3 with
catalogue/queue/settings kept. Updater now checks the public repo
UK-BreadEnjoyer/freya-ktv (`GET /repos/UK-BreadEnjoyer/freya-ktv/releases/latest`),
no token needed or embedded.
APK: ~/workspace/your_files/freya-ktv-1.4.apk (versionCode 5).

## Public repo
Cameron chose public instead of private (27 Dec): repo
UK-BreadEnjoyer/freya-ktv public, updater checks releases with no token.
(Sections 1.1–1.3 above describe the app under its old KTV Host name/repo.)

## 1.5 — Launcher icon
Approved FREYA-style icon (cream/brown/orange microphone + YA bubble) as
launcher icon all densities + adaptive icon. APK:
~/workspace/your_files/freya-ktv-1.5.apk (versionCode 6). Note: icon PNGs
are binary and cannot be pushed via the GitHub connector snapshot; they live
in android/app/src/main/res/mipmap-*/ locally.

## 1.6 — YouTube search + playback fix
Search instances refreshed (api.piped.private.coffee first; old list was
dead/bot-blocked). Embed page now loads from
https://com.cameron.ktvhost/yt-embed.html, intercepted in MainActivity and
served from assets, so YouTube gets the app ID as Referer identity
(error 153 / "This video is unavailable" from file:// + 127.0.0.1 before).
No plain-iframe guess after an IFrame API error, so lyrics no longer
advance while nothing plays. In-app version label fixed (was stuck 1.4).
APK: ~/workspace/your_files/freya-ktv-1.6.apk (versionCode 7), GitHub
release v1.6. Phone check needed: search 肆無忌憚, play it.
