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

## 1.7 — Pinyin, QR add, tap-to-hide controls
Pinyin/Jyutping toggle moved to bottom bar (A icon); roman.json now loads
via the intercepted app-ID origin (file:// fetch was blocked) and empty
roman caches from <=1.6 are invalidated. Guest POST body read as UTF-8
bytes not chars — Chinese titles hung the queue add ("Cannot reach the
host"). Controls auto-hide while playing and tap anywhere toggles them;
YouTube time updates no longer reset the hide timer, iframe tap-through.
APK: ~/workspace/your_files/freya-ktv-1.7.apk (versionCode 8), release
v1.7. Phone check needed. Source push pending at delivery.

## 1.8 — Automatic update prompt
Update check was manual-button only, so the app never told Cameron a new
release existed. Now checks on open, every 10 minutes, and on return to
the app; banner with Download update / Later (Later remembered per tag).
Includes all 1.7 fixes. APK versionCode 9, release v1.8.

## 1.9 / 1.10 — Traditional pinyin, QR tidy, ruby pinyin
Pinyin map merged with FREYA pinyinExtra (4,322 Traditional/less-common
chars; 燈/還/應該/顧 now covered), unknown CJK omitted from roman line,
cache v3. QR box/idle screen show only QR + larger code below, no URL.
1.10: pinyin/Jyutping as ruby above each character like FREYA, current
and next line, per-character highlight. versionCode 11, release v1.10.

## 1.11 — Simplified / Traditional lyrics switch
Bottom-bar 原/简/繁 button cycles original -> simplified -> traditional,
persisted. Conversion tables (OpenCC-derived, from FREYA zhConvert) in
roman.json zhT2S/zhS2T. versionCode 12, release v1.11.

## 1.12 — Intro auto-offset + tap sync
Cannot listen to embed audio (sealed; downloading it would be ripping).
Instead: compare MV duration with official-audio upload duration via
search; difference = extra intro, lyrics shifted automatically once per
song (toast shown, fine-tune in settings). Settings also has
"Singing starts now" tap-sync and "Auto-detect intro" retry.
versionCode 13, release v1.12.

## 1.13 — Tap-line sync
Settings -> Tap line to sync: full lyrics list (ruby pinyin, script
conversion applies), tap line being sung, offset set + saved per song.
versionCode 14, release v1.13.

## 1.14 — Banner, bigger animated lyrics, end cards
Scrolling "Next up" banner at top when queue non-empty. Lyrics bigger,
prev line fades out upward, current/next slide up (0.65s). YouTube
annotations off (iv_load_policy=3), iframe zoom-cropped 1.22x, and
auto-advance 2s before end when a next song is queued so end-cards
don't show. Note: YouTube gives no switch to fully remove end cards;
cards can still appear in last ~20s of a video with nothing queued.
versionCode 15, release v1.14.

## 1.15 — Drag / tap lyric sync on player
Drag vertically on lyrics scrubs offset live (30ms/px, indicator shown,
saved on release); tap prev/current/next line syncs to it instantly.
versionCode 16, release v1.15.

## 1.16 / 1.17 — Line highlight, tap-to-skip, offset mode, back
Line-by-line current line orange. Normal mode: tap line seeks song to
it, drag scrolls lyrics preview, release seeks. Bottom ±s offset-mode
toggle: drag scrubs offset, tap line syncs offset. Proper cog icon.
Android back closes panels/modals/player before exiting (JS __ktvBack).
versionCode 18, release v1.17.

## 1.19 — Smart import names, local analysis
Filename parsing: artist/title/English name any order, 《title>>,
mixed 薛之謙 Joker Xue; LRCLIB lookup tries swapped combos and adopts
real track/artist names. Word-by-word only for local files (streamed
= line-by-line). Local analysis: mid-channel vocal bandpass envelope
finds singing start (sets offset) and onset markers per character.
Heuristic — phone check needed. versionCode 20, release v1.19.

## 1.32 — AI vocal separation (local songs)
UVR MDX-Net (Kim Vocal 2 fp16 ONNX, 33 MB) downloaded once in player
settings (SHA-256 verified), then offline. Native ONNX Runtime
separates uploaded/watched-folder songs chunked on-device; vocal +
instrumental stems cached per song (WAV, ~10 MB/min each). Vocal cut
dial = separated singer level. Centre-channel fallback without stems.
YouTube streams unchanged (no audio access). APK now ~32 MB (ONNX
Runtime arm64 + armv7). versionCode 33, release v1.32.

## 1.67 — Separation engine removed, hook left for Cameron
The UVR MDX-Net / ONNX separation engine, model download and
auto-separation were removed. Buttons, queue, progress/cancel,
stem cache and stem playback routing all stay; existing stems
from older versions still play. Separate taps report
"Separation not available yet" until an engine is plugged in.

### Adding your own separation engine
1. Implement `SeparationEngine`
   (`android/app/src/main/java/com/cameron/ktvhost/SeparationEngine.java`)
   — the contract is documented in that file: song file in,
   vocal + instrumental stem files out, progress + cancel.
   Or write your code inside `StubSeparationEngine` and return
   `true` from `isAvailable()`.
2. Swap the one line in `StemSeparator`'s constructor:
   `new StubSeparationEngine()` -> your engine.
3. Reuse the helpers: `StemSeparator.decodeTo44100Stereo(file,
   cancellation)` for stereo float PCM, `StemSeparator.AacWriter`
   / `WavWriter` for writing stems.
4. Optional: re-enable auto-separation in `autoSeparate()` in
   `web/index.html` (hook comment there); the Settings
   "AI separation" toggle already stores the preference.
