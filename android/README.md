# AnyDown for Android

A fully self-contained Android app. yt-dlp, a Python runtime and ffmpeg are
bundled into the APK and run on the phone. No server, no computer, no Tailscale,
no network hop — paste a link, pick a quality, the file lands in
`Downloads/AnyDown/`.

This is a sibling to the web version in `../backend` and `../frontend`, not a
port of it. See [What carries over](#what-carries-over).

---

## Getting the APK

Download it from the
[latest release](https://github.com/vikas-kumawatt/AnyDown/releases/latest) and
open it on the phone. Android will ask you to allow installs from that source.
It needs Android 7 or newer.

- `app-arm64-v8a-release.apk` — the one you want for any phone from roughly 2017
  onward
- `app-armeabi-v7a-release.apk` — older 32-bit devices
- `app-universal-release.apk` — both, if you're not sure

Every release is signed with the same key, so a new one installs over the old one
and keeps your data.

### Making a release

GitHub Actions builds everything, so you never need Android Studio.

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts` and merge that
   into `main`.
2. Publish a GitHub Release with a new tag, `v` plus the version name, on `main`.
3. The **Android APK** workflow runs the tests and lint, builds the minified APKs,
   signs them in a separate job that runs nothing else, and attaches them to the
   release.

Pushes to `main` and pull requests that touch the app are built too. Their
**anydown-debug-apk** artifact is signed with a throwaway key, so Android won't
install a release build over a debug one (or the reverse): uninstall first when
switching.

<details>
<summary>Release signing setup (once)</summary>

The release build reads its key from four repository secrets
(**Settings → Secrets and variables → Actions → New repository secret**):

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | the keystore file, base64-encoded |
| `ANDROID_KEYSTORE_PASSWORD` | the keystore's password |
| `ANDROID_KEY_ALIAS` | the key's alias |
| `ANDROID_KEY_PASSWORD` | the key's password |

Create a key with the commands below. They keep it in your home folder and not
in this one, where it could end up in a commit for everyone to see:

```bash
keytool -genkeypair -v -keystore ~/anydown-release.jks -alias anydown \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 ~/anydown-release.jks   # the ANDROID_KEYSTORE_BASE64 value
```

**Back the keystore and passwords up somewhere safe.** Every future update
must be signed with the same key; lose it and the next release can only be
installed after uninstalling the app.

</details>

<details>
<summary>Building locally instead</summary>

Needs JDK 17 and the Android SDK. No Gradle wrapper is committed (a wrapper JAR
is a binary blob), so either open `android/` in Android Studio and let it
generate one, or:

```bash
cd android
gradle wrapper --gradle-version 8.14.3   # once
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

</details>

<details>
<summary>Changing a library or plugin</summary>

`gradle/verification-metadata.xml` holds a checksum for every library and plugin the
build uses, and a file that doesn't match stops the build. After changing a version,
or on a Dependabot pull request that does, add the new ones and commit the file:

```bash
# The empty folder matters: files Gradle already has aren't written down.
GRADLE_USER_HOME="$(mktemp -d)" gradle --write-verification-metadata sha256 \
  :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
```

A new library also has to be added to `app/src/main/assets/licences/NOTICES.txt`; a
test checks.

</details>

---

## Using it

- **Paste a link**, tap Fetch, tap a quality.
- Or **Share → AnyDown** from YouTube/TikTok/etc. The app pulls the URL out of
  the shared text and reads it straight away. Choose a **default quality** under
  **DOWNLOAD SETTINGS** and shared links download without another tap, up to five at a
  time. More than that are listed first.
- **Playlists**, posts with several videos, and several links pasted together
  open as a list to pick from (the first 200 of a playlist, 50 pasted links).
- **MP3** is converted on the phone and gets the title and cover art. **Audio only** is
  the original audio, untouched.
- **Subtitles** are off by default. Once on, they're put inside the video when
  the site has them, including automatic ones. If they can't be fetched the
  video is saved without them and the app says so.
- Files go to `Downloads/AnyDown/`, and are handed to the media scanner so they
  show up in your gallery and the Files app.
- Finished downloads and recreated videos have **Open** and **Share**. Failed or
  stopped downloads have **Retry**, which carries on from what was already
  fetched. Those pieces wait in `Downloads/AnyDown/Unfinished/` and are deleted
  when the download finishes or its entry is removed.
- The list survives closing the app. **Clear list** never deletes your files, and
  keeps downloads you can still carry on with. **Remove** drops one of those.
- On Android 10 and older the app asks for storage permission the first time it
  saves something. Newer versions don't need it.
- **Update** in the top right updates the bundled yt-dlp in place. This is how
  you fix a platform that stopped working — no new APK needed. It's the one real
  advantage this build has over the hosted version, where fixing extractor rot
  means a redeploy. The download is checked against the SHA-256 that yt-dlp
  publishes with it, and the old version comes back if the new one doesn't start.
  Both come from yt-dlp's GitHub releases, so this catches a damaged or swapped
  file, not a takeover of yt-dlp itself.

- If your network blocks a site, **ADVANCED** takes a proxy, or finds a free public
  one that works right now.

Downloads run in a foreground service with a progress notification. That isn't
decoration: Android freezes background processes, and without it any download
longer than a few seconds dies as soon as you leave the app.

---

## Recreate

Rebuilds a finished edit (the reference) from your original footage, without the
text on top.

1. Pick the reference, and the originals it was cut from: films, clips or still
   images.
2. Choose the quality (720p or 1080p), aspect ratio (1:1, 4:5, 3:4, 9:16, 16:9,
   4:3 or 3:2), framing, and whose sound to keep.
3. It finds where each shot came from, including speed changes, reversed and
   mirrored clips, freeze-frames, crops, fades and glitch transitions, and shows
   each one next to the reference.
4. Fix anything that's off, then render. For each shot you can change the source,
   start time, speed, crop and effects, or split, join or remove it. Later changes
   only re-render the shots they touch.

Finished videos go to `Downloads/AnyDown/`. Projects are kept in the app, with
copies of their videos, until you delete them.

Each shot is marked:

| Mark | Meaning |
|---|---|
| **Match** | Found, nothing to do |
| **Check** | Found, but have a look. Either it's less certain, or the original is cropped differently and doesn't show everything the reference does |
| **Not found** | Nothing in the originals looks like it, so it stays black. The edit may be using another clip there: add that one, or set the shot by hand |
| **Glitch** | A glitch transition, made again on your own footage |
| **Black** | The reference is black here too |
| **Manual** | You set it yourself |

**Glitch transitions.** A few frames of black, flat colours, or a torn or
upside-down picture between two scenes are an effect the editor added, so they're in
no original. The app works out what happens on each frame and does the same to the
scene before it. The timing and colours follow the reference, but the exact
shapes differ. **Remove glitch** in the shot's settings lets the scene play on
instead.

**Fast flashes.** When several scenes flash by, each is looked for by itself. The
finished video has 30 frames a second, so scenes that swap faster than that can't
all be shown.

**Several at once.** Pick several references cut from the same originals and each
becomes its own video. They're done one after another, and one that fails or
needs checking doesn't hold up the rest. The originals are copied and read only
once.

**Whole films.** An original can run for hours. The app skims it for the likeliest
place and reads only that closely. If the edit also uses scenes from elsewhere, it
looks through the whole film, which adds several minutes on a phone, but only once
for all the references of that film. The phone is kept awake while it works, so you
can leave the app.

**What it can miss.** Very short, very blurry or nearly blank shots, and dark
scenes that look like many others.

---

## Google Drive upload (optional)

Expand **GOOGLE DRIVE** on the home screen to connect a Google account and
upload finished downloads straight to a Drive folder (default: `AnyDown`).

- Uses only the non-sensitive `drive.file` scope — AnyDown can only see the
  folder and files it creates itself, never the rest of your Drive.
- An upload that loses its connection keeps trying for about a minute and a half and
  carries on from where it got to. **Retry Drive** later does too, for as long as
  Drive remembers the upload (about a week).
- Each download goes where the settings said when you started it. Changing the
  folder or account later only affects new ones.
- Optional **Delete local copy after upload** removes the phone file only
  after Google Drive confirms the upload ID. If an upload fails or access
  expires, the local file is kept safely in `Downloads/AnyDown/` and you can
  tap **Retry Drive** / **Upload to Drive** on that job later. Disconnecting
  switches it off.
- **Disconnect** also asks Google to end AnyDown's access. If Google can't be told,
  the app says so and links to the page where you can do it yourself.

<details>
<summary>One-time Google Cloud setup (required before connecting)</summary>

No client secret or `google-services.json` is stored in the APK. Google Play
Services authorizes the app using its package name (`com.anydown.downloader`)
and signing certificate SHA-1 fingerprint.

1. Open [Google Cloud Console](https://console.cloud.google.com/) and create
   (or select) a project.
2. **APIs & Services → Library** → enable **Google Drive API**.
3. **Google Auth Platform / OAuth consent screen**:
   - Choose **External**, fill in App name (`AnyDown`) and your email.
   - Add the non-sensitive scope `https://www.googleapis.com/auth/drive.file`.
   - Under **Audience → Test users**, add the Google account(s) you'll sign in
     with while the app is in Testing mode.
4. **APIs & Services → Credentials → Create credentials → OAuth client ID**:
   - Application type: **Android**
   - Package name: `com.anydown.downloader`
   - SHA-1 certificate fingerprint: grab it from the keystore that signed the
     APK you installed:

     ```bash
     # Release keystore (for tagged GitHub Releases)
     keytool -list -v -keystore anydown-release.jks -alias anydown | grep SHA1

     # Debug keystore (if you build locally)
     keytool -list -v -keystore ~/.android/debug.keystore \
       -alias androiddebugkey -storepass android | grep SHA1
     ```

   *(If you get `UNREGISTERED_ON_API_CONSOLE` or `DEVELOPER_ERROR` when
   tapping **Connect Google Drive**, double-check that the SHA-1 matches the
   exact APK you installed — debug APKs from CI use a throwaway key per build,
   so use signed release builds for Drive upload.)*

</details>

---

## What carries over

Almost none of the backend, and that's the correct outcome. The streaming
pipeline, ffmpeg pipe muxing, fragmented MP4, CORS, rate limiting, the
concurrency cap, the merge-size guard and the SSRF allow-list all existed to
solve problems that only appear when bytes cross a network. On-device, yt-dlp
downloads and merges by itself.

What did carry over is the judgement, ported to Kotlin and unit tested:

| File | Ported from | What it decides |
|---|---|---|
| `domain/FormatPlanner.kt` | `backend/app/extractor.py` | Which qualities to offer, one per resolution, progressive over merge, avc1/MP4 over VP9/WebM, and the MP4-vs-MKV container call |
| `domain/Platforms.kt` | `backend/app/platforms.py` | Naming the site behind a link, with look-alike hosts never mistaken for the real one |
| `domain/Errors.kt` | `backend/app/errors.py` | Turning yt-dlp stderr into something readable |
| `domain/Filenames.kt` | `backend/app/streaming.py` | Filename sanitising, size and duration formatting |

Everything in `domain/`, including the shot matching behind Recreate
(`domain/recreator/`), deliberately stays off Android's own APIs, so CI unit tests
it on the JVM. Everything platform-specific sits behind it.

Two changes worth knowing:

**No size limit.** The server swaps very large downloads for a lower quality, to
stay within its bandwidth and time limits. Your phone has neither, so you get
whatever you pick — including 1440p and 2160p. Those are usually
VP9/AV1, which MP4 can't hold reliably, so the label will say **MKV**. VLC plays
them; Android's default gallery sometimes won't.

**No check on where a link points.** The server refuses links to private
addresses, so nobody can use it to reach inside its own network. There's no server
here, so anything that parses as an http(s) URL is passed on to yt-dlp, which
supports well over a thousand sites. `Platforms.ALL` only names the site; an
unlisted one still works. Threads, TeraBox and Reddit are tried by the app's own
code first (`data/CustomResolvers.kt`).

---

## Known risks

**ffmpeg is the weak link.** Without it yt-dlp can't merge separate video and
audio streams, which caps most platforms near 720p and breaks sites that offer
*only* separate tracks — Dailymotion and Threads among them. `ffmpeg-kit` was
retired and pulled from Maven in April 2025; this project uses the
`io.github.junkfood02.youtubedl-android:ffmpeg` artifact instead, which ships its
own binaries.

The app no longer hides this. When ffmpeg is missing the top bar reads
**LIMITED**, a warning notice explains why, and a link whose every option needs
merging reports exactly that rather than claiming no media was found. That last
case used to look like a broken extractor and was in fact a missing ffmpeg.

**Sideloading is getting stricter.** Google's developer verification opened to
all developers in March 2026 and starts enforcing on 30 September 2026 in Brazil,
Indonesia, Singapore and Thailand, expanding globally including the US in 2027.
It isn't a ban: apps from unverified developers will need an advanced install
flow with a 24-hour wait, or ADB from a computer, and there's a separate track
for hobbyists. Worth registering before it reaches your region. Google Play is
out regardless — its policy on downloading YouTube content matches Apple's.

**APK size.** A Python runtime plus yt-dlp plus ffmpeg per ABI is not small.
Install the arm64-v8a APK rather than the universal one, and drop `armeabi-v7a`
from `abiFilters` in `app/build.gradle.kts` if you want it smaller still.

---

## Legal

Unchanged from the web version: personal use only, on content you have the right
to download, public content only, no DRM. Most platforms' terms prohibit this
regardless of intent. Don't redistribute what you download.
