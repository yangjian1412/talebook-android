# Talebook Android

This project is open source under the [Apache License 2.0](LICENSE).

[简体中文](README.md) · **English**

> Current version: `3.4.7`
>
> Talebook Android is a third-party Android reading client for the [talebook](https://github.com/talebook/talebook) server. The project's position is: **the app owns the reading experience; the talebook server only stores books, handles login and serves book files.**

[![GitHub Repo](https://img.shields.io/badge/GitHub-repository-blue?logo=github)](https://github.com/yangjian1412/talebook-android)

## Features

### Where reading starts

- By default, a signed-in app opens the library home page. You can also skip sign-in and go straight in (local bookshelf and settings only).
- Settings control which tabs are shown on the home screen: library only / local only / both.

### What is implemented

- The local reader is built on Readium Kotlin Toolkit 3.4.0.
- EPUB and PDF through the Readium navigators.
- Remote streaming reading with the login cookie, when a book is not cached.
- When a book is cached, the app's private cache is preferred.
- Manual "cache this book".
- Optional automatic caching over Wi-Fi.
- Configurable cache size limit.
- One-tap clearing of the reading cache.
- Cache usage reporting.
- Reading progress is saved locally in Room.
- The last locator position is restored when a book is opened.
- Immersive throughout: the navigation bar is hidden from app start, the status bar stays by default; during reading it can also be hidden in advanced settings, and the progress corner shows the current time.
- The reader toolbar floats over the page; showing or hiding it never changes the WebView padding or height, so nothing reflows.
- Bookmarks: add, list, jump, delete.
- Default bookmark titles prefer a text summary near the current position.
- Table of contents panel with jumps.
- Notes: selection notes, notes at the current position, highlights, jumping from the list, editing, deleting.
- Full-text search basics: search text elements, list results, jump to a result.
- Reading settings: font size, line height, separate horizontal / vertical page margins, brightness, scroll mode, keep screen on, theme background and text colour.
- Advanced reading settings: font family (default / serif / sans-serif / monospace), volume-key page turn, tap page turn, tap page turn in scroll mode, paragraph spacing, letter spacing, line spacing, publisher styles, force publisher fonts, hide the status bar while reading.
- Tapping the progress number opens a jump box: jump by percentage or by page / reading-order number.
- Export reading records, bookmarks and notes to `Download/talebook/`.
- Import the most recent backup from `Download/talebook/`, de-duplicating bookmarks and notes.
- PDF via Readium PDFium: opening, progress saving, bookmarks, notes at the current position, reverse-L tap page turn, volume-key page turn, percentage and page jumps.
- Text-to-speech (TTS): the phone's built-in engine, Microsoft Edge online voices, and your own OpenAI-compatible services (`/audio/speech` or `/chat/completions`); switch engines, audition a sentence, sentence-level highlight, playback continues on the lock screen.
- The library home shows the cached first screen (Refresh in the corner plus pull-to-refresh); an unconfigured server shows an empty state card.
- Local bookshelf: pick a folder through SAF as a library without copying the source files; epub / pdf / txt can be read. The recent-reading screen tags local books and library books separately.
- TXT is converted to a cached EPUB automatically, with encoding detection, chapter outline and cache reuse; the same TXT is not converted again.
- Foldables can show the cover of the current book on the outer screen (experimental, verified on the Xiaomi 18 Fold only).
- Settings expose switches such as "skip sign-in", "home tabs" and "local bookshelf".
- Settings → Appearance switches the desktop icon (classic purple / warm orange pages / ink purple with gold bookmark); About carries the GitHub repository link and a check-for-updates action.

## Changelog

### 3.4.7

- "Check for updates" can now download and install in place: when a new version is found a confirmation dialog shows the package size and suggests Wi-Fi; "Download and install" downloads inside the app (via the system DownloadManager, with progress in the notification shade), verifies the APK signature against the installed app, then opens the system installer.
- The first time, it takes you to grant "install unknown apps"; once granted the row reads "downloaded, tap to install" — one more tap and the installer opens. The permission is only needed once.
- "Open release page" stays in the dialog as a fallback (when GitHub downloads are slow or blocked); failures show the reason and tapping the row retries.

### 3.4.6

Two small features in this release.

- Desktop icon switching: Settings → Appearance now has a "desktop icon" row with three sets to start with — classic purple (the 书 glyph), warm orange pages, and ink purple with a gold bookmark. Tap one and the launcher icon changes; bookshelf, progress and login are untouched. Switching closes the app (the system closes the task that belonged to the old icon); reading progress is not affected, and opening the app again shows the new icon. Adding more icons later is one set of mipmaps plus one line in the list.
- About: the project's GitHub link was already there; the new "check for updates" row queries the latest GitHub release. When there is a newer version the row turns into "open the release page to download" and tapping it opens the page in the browser.

### 3.4.5

This release is about large books opening slowly, image pages taking a long time, and occasional torn images.

- The cause of the slowness is now confirmed: Readium reads a book on the server in random 8 KB pieces and drops the rest of each response as soon as it has its piece — a connection is only recycled once its body is fully read, so every piece pays for a fresh TCP + TLS handshake (measured against this server: reusing a connection 0.01 s, opening a new one from 0.13 s, and 0.35–0.5 s on a phone). One 900 KB scanned plate = more than two hundred pieces ≈ two minutes of blank page. A text page is a few KB and fits in one response, which is why no other book was ever slow.
- Two changes together: ① every request we send now has a fixed range, and we always read it to the end and close it, so connections are reused instead of renegotiated; ② the first time a position in the file is touched we fetch a whole run of it into memory, sized from the zip central directory — 64 KB for small things (text, manifests) and the complete entry plus 512 KB ahead for images. The following few hundred 8 KB reads then hit memory. A scanned plate goes from two hundred connections to one or two.
- The cache is shared for the whole process: leaving a book and opening it again neither re-parses the directory nor re-fetches what you already read. The limit is 24 MB with least-recently-used eviction; it lives in memory only, disappears when the app exits and uses no disk. The extra bytes we fetch are the ones read next; the only waste is at most one window (512 KB) when you jump chapters.
- Opening a book no longer streams 4 MB just to find the directory: we read the last 66 KB to locate the end-of-central-directory record, then fetch the directory itself at its recorded offset and length (the maths volume's directory is only 45 KB).
- Response headers now describe the bytes actually handed over: when a header talks about a different range, the reader lines the bytes up in the wrong place — that is how images ended up torn.
- Opening a book no longer computes the whole book's page-position table on the UI thread (the reading order is passed to Readium), so the first screen of a large book does not sit there for tens of seconds.
- Problems like these are now visible: Readium's own logging (including failures in the resource streams it hands to the WebView) went to Timber with nobody listening and was swallowed; it is now connected (tag `TaleJs`), and a book that fails to open leaves its exception behind (tag `TaleReadium`).

### 3.4.4

Everything in this release is about read-aloud (TTS).

- Edge online voices switched to the phone's built-in voice after one sentence. That sentence had in fact been read in full; it was only that `MediaPlayer` reported "error" instead of "completion" at the end (Edge returns an MP3 stream without length information), so we treated it as a failure and switched the whole session to the built-in engine. It is now treated as completion and the same voice keeps going.
- A single transient failure while reading online (dropped connection, slow service) no longer falls back immediately: the sentence is retried once first, and only a second failure switches engines. Some devices fire neither playback callback; polling covers those: if playback stopped, the sentence is considered finished.
- Third-party services (Xiaomi MiMo, self-hosted ones) no longer read out ！ ？ …… —— and 「」《》 as odd sounds: those marks are rewritten into what the model expects (ASCII . , ; : where a pause belongs, ! ? for tone, decorative quotes and title marks become a space), and a "sentence" that is only punctuation (「……」, 「——」) never enters the queue. Built-in and Edge voices are left alone — Chinese intonation still needs those marks.
- Full-width digits and letters (１２３４, ａｂｃ) are folded to normal ones: those models read them one character at a time.
- The "audition" sample now contains a question, so a service that reads question marks out loud can be heard right there.

### 3.4.3v3

- Fixed "open the menu, close it, and the page jumps back to the first page of the chapter": closing the menu no longer re-seeks (the menu is drawn over the text; the layout has not changed, so nothing needs re-positioning).
- Reading progress now records "which page of this chapter": in page mode Readium restores a position only from a URL `#id` or from a "page within the chapter" proportion, and the locator it reports itself has neither, so it could only land at the start of the chapter. With the proportion saved, reopening a book returns to the same page.
- After operations that reflow the page (font size, margins, line height, theme), if the position gets pushed back to the start of the chapter it is restored automatically.
- Progress not being saved, the summoned menu not hiding as you turn pages, and percentage jumps landing at the start of a chapter turned out to be the same bug: Readium only reports "where you are" once the whole book's position table has been computed, and it computed it on the UI thread, so while it was stuck nothing was reported. It is now computed in the background while the book is opened.
- Swiping to turn a page with the menu open now collapses the top and bottom bars as well (this worked for some books only).
- Books with very long chapters (merged books, epubs converted by calibre) used to fall back to the beginning every time; they now stay put.

### 3.4.3v2

- Two-page spread is now decided by the reading surface width (renamed "wide-screen two-page"): two pages whenever the width is enough (650 dp or more: tablets, phones in landscape, foldables with a wide inner screen), regardless of orientation; phones in portrait and foldable outer screens stay single-page.
- Folding, unfolding and rotating switch it automatically — no need to flip the setting or rotate again; the first time a book is open it also follows the width at that moment.
- Turning on two pages no longer switches off "scroll mode"; the version shown in "About" is read from the installed package instead of being hard-coded.

### 3.4.3

- Read-aloud (TTS) completed: engines can be switched. Settings → Read aloud ships with two: the phone's built-in engine (offline, unlimited) and Microsoft Edge online voices (free, nothing to configure, you only choose a voice).
- "Add a TTS service" accepts any number of your own services, either of two OpenAI-compatible interfaces: `/audio/speech` (self-hosted, Kokoro-FastAPI and the like) or `/chat/completions` (Xiaomi MiMo and the like); each keeps its own URL, key, model and voice, and you pick one while reading.
- When configuring a service you can load the list of models and voices (or type your own) and audition a sentence first; voices are stored per service, so switching services never overwrites another's choice.
- Online services are used over Wi-Fi by default (can be turned off); a bad network or a failing service falls back to the built-in engine with the reason shown. The next sentence's audio is fetched ahead of time; audio plays from memory only — nothing is written to disk and none of it counts against the reading cache.
- Foldables can show the cover of the current book on the outer screen (experimental, verified on the Xiaomi 18 Fold only): with the inner screen in use the outer screen shows the cover, and powers down when it is not needed.

### 3.4.2

- EPUB / PDF / TXT files can be opened straight from other apps such as the file manager (`ACTION_VIEW`).
- The app can be chosen as the default reader in the system "open with" list.

### 3.4.1

- Fixed percentage jumps in EPUB always landing at the start of the nearest chapter: position by real page using `publication.positions()`.
- Removed the unused `goToProgress()` dead code.

### 3.4.0alpha

- Engine upgraded to Readium 3.4.0 (AGP 9 / Gradle 9.3 / Kotlin 2.4, compileSdk 37).
- PDF reading: scroll mode is continuous vertical scroll, page mode is horizontal left/right; fixed the total page count showing as 1 (now `metadata.numberOfPages`).
- PDF page-number and percentage jumps position by the actual page.
- Progress percentage, the jump box, and bookmark/search progress all keep two decimals consistently.
- Fixed the top bar colour not being applied to the status bar when the status bar was visible; the status bar is hidden while reading by default.
- Tap-to-scroll and tap-to-jump are disabled in PDF scroll mode.
- PDF page mode in landscape fits by height (no longer cropped to width).
- Room annotation processing moved to KSP.

### 2.3.2

- Added custom font support.
- Added four preset image backgrounds.
- Fixed a bug where import could not find the file.

### 2.3.1

- Added top / bottom page margin adjustment.
- Fixed the bug where those margins could not be changed.

### 2.3.0

- Reader fonts reduced to four choices: default, serif, sans-serif, monospace.
- Fixed letter spacing, line spacing and paragraph spacing having no effect. Top / bottom margins were removed, pending a fix.
- Fixed inconsistent page layout after a progress jump.
- Fixed a crash when a foldable was in landscape (needs testing).
- Fixed a display bug after jumping to a progress position.

### 2.3.0beta

- Two pages in landscape: a "two pages in landscape" switch in reading settings; when on, landscape or an unfolded foldable lays out two side-by-side pages with a CSS two-column layout; portrait goes back to one page. The switch is stored per user.
- Application version raised to 2.3.0beta.

### 2.3.0alpha

- Several server flavours: the sign-in screen and settings can switch between Talebook, MyBooks and OPDS.
- OPDS support: standard OPDS 1.2 libraries over HTTP Basic authentication (no shelf / collection / reading-state support).
- MyBooks support: based on PoxenStudio/mybooks (a fork of talebook v25.06.26), calling /api/access, /api/wants and /api/all, with no captcha.
- Server abstraction: a `ServerType` enum, `ServerCapabilities`, a `ServerAdapter` interface and factory; the existing talebook endpoints moved behind `TalebookAdapter`.
- OPDS client: a lightweight self-written `OpdsClient` (HTTP Basic interceptor), `OpdsRepository`, `OpdsXmlParser` and `XmlLite` (on XmlPullParser).
- `LibraryServerConfig` extended with serverType, httpBasicUser, httpBasicPass — all nullable to keep old data readable.
- `Book` model extended with wants / shelf / favorite / readState / downloadUrl / source as a normalised model shared by all server types.
- `SettingsRepository` exposes activeServerType / activeHttpBasicUser / activeHttpBasicPass flows so the UI can remember the last choice.
- Settings and sign-in: a server-type FilterChip in the library dialog; the OPDS Basic Auth fields moved so the form is not duplicated.
- OPDS credentials: after a successful connection test `OpdsLoginForm` stores the Basic Auth credentials, prefilled on the next start.

### 2.2.3beta3

- Native GeeTest v4 support: **not yet field-tested**. When the server enables the GeeTest captcha, the app probes `api/captcha/config` on the sign-in screen and in the library settings, loads the `gt4.js` SDK in a built-in WebView to finish the puzzle / slider challenge, then submits the four parameters (`lot_number`, `captcha_output`, `pass_token`, `gen_time`) to `api/welcome` / `api/user/sign_in`, and the server does the final check against GeeTest's `/validate`.
- New WebView component: `app/src/main/java/com/talebook/app/ui/components/GeetestCaptchaView.kt`, returning the GeeTest result to Kotlin through `addJavascriptInterface("AndroidBridge")`. The HTML lives in `app/src/main/assets/geetest.html` and is released with `destroy()` from `DisposableEffect` when no longer needed.
- API extensions: four optional fields (GeeTest) on `TalebookApi.loginWithCode` / `loginWithPassword`, a `GeetestParams` data class in `AuthRepository`, and an optional `geetest` parameter on `unlockSite` / `loginWithPassword`.
- GeeTest and image captcha coexist: `CaptchaStatus.Image` shows a PNG plus a field, `CaptchaStatus.Geetest` shows the WebView, and the request posts itself once verification passes — no confirm button.
- Fully compatible with the existing sign-in modes: no captcha, image captcha and GeeTest are chosen by server configuration; cookies stay separated per host; multi-library switching and session persistence are unchanged.
- **Known risks**: the GeeTest SDK depends on CDNs outside China (`static.geetest.com`, `gcaptcha4.geetest.com`) and may time out on mainland networks; some custom ROMs replace the WebView implementation and may report an "unsafe environment" — the server would have to disable GeeTest, or the user signs in through a browser first.
- **Test status**: the current APK has been run locally; **the end-to-end flow has not been verified against a real GeeTest-enabled server** — feedback from anyone running one is welcome.
- Application version raised to 2.2.3beta3.

### 2.2.3beta2

- Full captcha support: the client now supports the server's image captcha (image provider). When the server enables a captcha, the sign-in screen and the library settings probe `api/captcha/config` and show the image, a field and a refresh button; the correct code is required before signing in, and its cookie is persisted by OkHttp (valid for 2 minutes).
- GeeTest v4 is not built in yet: when the server uses GeeTest, an explanatory note points the user to signing in once through the web UI so a cookie exists.
- Consistent multi-library sign-in in settings: every new or edited library goes through the full flow — probe unlockSite → probe the login captcha → ask for the access code and then the captcha if needed. Cookies are stored automatically afterwards (OkHttp PersistentCookieJar).
- Shared `UnlockSiteDialog` / `LoginCaptchaDialog` components (`app/src/main/java/com/talebook/app/ui/components/CaptchaDialogs.kt`) reused by the sign-in screen and settings.
- Application version raised to 2.2.3beta2.

### 2.2.3beta1

- Fixed access-code sign-in failing against talebook v26.9.1+: the field sent to `api/welcome` was corrected from `code` to the `invite_code` the server expects.
- talebook private mode (INVITE_MODE) support: the server dialog gained an "enable private mode" switch and, when on, an access-code field; sign-in first calls `api/welcome` to unlock the site, then continues with password, access code or guest.
- Backwards compatibility: the new `LibraryServerConfig` fields are nullable, so old JSON still deserialises.
- Application version raised to 2.2.3beta1.

### 2.2.3beta1 addendum (captcha support)

- Server image captcha support (image provider; talebook has none configured by default): the password form probes `api/captcha/config` and, when enabled, shows the image, a field and a refresh button. Both `api/welcome` (unlock site) and `api/user/sign_in` require `captcha_code` when a captcha is active. The captcha cookies (`captcha_answer` / `captcha_generate_time`) are persisted by OkHttp's `PersistentCookieJar` for 2 minutes.
- GeeTest v4 is not built in: when the server uses it, the sign-in screen explains that a first sign-in through a browser establishes the cookie that later sessions reuse, instead of showing nothing.
- Automatic refresh on failure: `captcha.invalid` fetches a new image by itself.
- Servers without a captcha are unaffected: `config.enabled = false` or `scenes.login/welcome = false` means no captcha UI, exactly as before.

### 2.2.2beta2

- The built-in default server address was removed: the first start must configure a server URL; nothing is filled in automatically.
- The current book and chapter title are shown while reading: centred under the progress bar as “book > chapter”, each truncated with an ellipsis after 12 characters.
- Advanced settings split into separate switches: hide the status bar / hide the clock / hide book and chapter titles, all on by default.
- Ranges: font size 50%–300%, line height 0.5–3, margins 0.5–3, brightness 0–100%, letter spacing 0–10, paragraph spacing 0–4.
- Application version raised to 2.2.2beta2.

### 2.2.2beta

- Paragraph highlighting during read-aloud: the paragraph containing the sentence being spoken is highlighted in light blue, and pages turn with the audio.
- Audio focus handling: a call or another app playing audio pauses reading; it resumes afterwards.
- The reading panel gained a battery-optimisation note and a “battery optimisation settings” button, fixing playback being blocked in the background on some devices.
- Application version raised to 2.2.2beta.

### 2.2.2alpha

- Playback behind the lock screen: with reading started, audio continues on the lock screen (foreground service + WakeLock; no notification controls yet).
- Reading settings panel became a sheet sliding in from the top, sharing the screen with the mini player.
- Reading controls are icons now: the mini player and the settings panel use standard Material icons for play / pause / previous sentence / next sentence / close.
- Status bar handling: the mini player and the settings panel avoid the status bar and the display cutout.
- Application version raised to 2.2.2alpha.

### 2.2.1b

- Fixed some EPUBs refusing to change font or font size.
- Reworked the “force publisher fonts” switch: when off, CSS `!important` overrides the publisher's inline styles (size included), so font and size work in every book.

### 2.2.0

- The web reader was removed; every reading entry point now uses the Readium-based local reader.
- Local bookshelf added: pick a local folder through SAF without copying files; epub / pdf / txt.
- TXT reading upgraded: converted to EPUB on the fly, chapter outline detected automatically, conversions cached, UTF-8 / UTF-16 / GB18030 / GBK supported.
- Better library start-up: cached first screen, pull-to-refresh, an empty state when no server is configured.
- Sign-in is no longer forced: local bookshelf and settings are reachable without it.
- The navigation bar is hidden globally; the reader keeps the status bar by default and can hide it in advanced settings.
- The reader is always the immersive overlay toolbar; the non-fullscreen layout is gone.
- Vertical and horizontal page margins can be set separately.
- Recent reading now labels the source, so local books and library books are distinguishable.
- Added a start-up screen; signed-in users no longer see the sign-in page.
- Reader themes and backgrounds rebuilt; the EPUB page layer applies background and text colours through Readium preferences.
- Fixed local-book progress, bookmarks and notes being stored under the local book id.

### 2.1.0

- Cache management completed, with download progress.
- Font and background colour settings and presets added.
- Notes can be exported per book as Markdown.
- Reading of some books fixed.
- Theme colour settings for the app itself.
- Interface restructured into three tabs with a configurable home page.
- Recent-reading home added, with editing, pinning / moving to top and collapsible groups.
- Multiple libraries supported.
- Fixed a white screen when reading large-font EPUBs remotely in the WebView; added the “force publisher fonts” switch.

## Planned

- Better search results: list summaries, empty states, an in-progress state, paging / load more.
- Note colours.
- Real page-turn animation: slide, cover and similar effects still need verification or our own implementation (Readium 3.4 only offers smooth on/off, so the UI does not expose it).
- PDF work: text search in text PDFs, selection notes in text PDFs, verifying fit-width / fit-page; scanned PDFs needing OCR are out of scope for now.
- TTS ideas: media controls in the notification (lock-screen transport), live preview of rate and pitch, voices in other languages.
- Font picking.
- A localised app interface (Chinese / English UI inside the app itself).
- Top / bottom page margins.
- Better ways to jump to a position.

## Tech stack

- Kotlin 2.4.20
- Jetpack Compose
- Jetpack Navigation Compose
- DataStore Preferences
- Room 2.7.1 (annotation processing through KSP)
- Retrofit 2.11.0 + OkHttp
- Coil 2.7.0
- Readium Kotlin Toolkit 3.4.0
- Readium PDFium Adapter

## Format support

| Format | How it is handled |
|---|---|
| EPUB | rendered directly by Readium |
| PDF | Readium PDFium navigator |
| TXT | converted to a cached EPUB and rendered by Readium; chapter outline, encoding detection and cache reuse, with bookmarks / notes / TTS / settings fully shared |
| AZW3 / MOBI | converted to EPUB through talebook's `/get/extract/{bookId}/` and then read; the conversion result can be cached |

## Local data

Local reading data lives in Room:

- `reading_progress`: the reading progress locator.
- `reader_bookmarks`: bookmarks.
- `reader_annotations`: highlights and notes.
- `reader_cache`: metadata about the reading cache.

Book files are cached in the app's private directory and do not depend on the public download directory, which is used only for data the user exports or downloads on purpose.

## Building

Current configuration:

| Item | Version |
|---|---|
| minSdk | 26 |
| targetSdk | 36 |
| compileSdk | 37 |
| AGP | 9.1.1 |
| Gradle Wrapper | 9.3.1 |
| Kotlin | 2.4.20 |

Debug APK:

```bash
./gradlew assembleDebug
```

Windows PowerShell:

```powershell
.\gradlew assembleDebug
```

## Design principles

- The app is the reading entry point; talebook is the book storage server.
- The local reader comes first: the core reading experience does not depend on a web reader.
- The local bookshelf and the library work independently: skip sign-in and you read local books only; sign in and both are available.
- Bookmarks, notes and progress are saved locally and reliably first.
- No account-level sync between devices for now; import / export covers moving data.

## Acknowledgements

- Thanks to [@codepigai](https://github.com/codepigai) for many rounds of on-device testing and bug reports: a good number of the reproductions and fix verifications came from him trying the same thing over and over.
