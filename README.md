# AnyDown

Download videos, photos and audio from a link, and rebuild video edits from the
original footage. There are two versions, and they work independently:

| | Android app | Web version |
|---|---|---|
| Runs on | your phone, with no server | your own server, used from a browser |
| Downloads | yes | yes |
| Playlists, MP3, subtitles | yes | no |
| Resolution | whatever the site offers | the same, up to a size limit |
| Recreate video edits | yes | no |
| Google Drive upload | yes | no |

```
android/    Kotlin app, everything runs on the phone  ->  APK, GitHub Releases
frontend/   React + Vite + Tailwind SPA               ->  Netlify
backend/    FastAPI + yt-dlp + ffmpeg                 ->  Azure Container Apps
deploy/     one-time Azure setup script
render.yaml Render blueprint, the previous backend host
PRD.md      the web version's original plan, kept for history
```

---

## Android app

**[Download the latest release](https://github.com/vikas-kumawatt/AnyDown/releases/latest)**
and open the APK on your phone. It needs Android 7 or newer.

| File | For |
|---|---|
| `app-arm64-v8a-release.apk` | almost every phone since about 2017 |
| `app-armeabi-v7a-release.apk` | older 32-bit phones |
| `app-universal-release.apk` | both, if you're not sure |

New releases install over the old one and keep your data.

**Download**
- Paste a link, or share it to AnyDown from another app.
- Playlists, posts with several videos, and several links at once.
- Any resolution the site offers, MP3 with cover art, and subtitles inside the
  video.
- Stopped and failed downloads carry on from where they got to.
- Optional upload to your Google Drive.
- When a site changes and stops working, **Update** fetches a newer yt-dlp
  without a new APK.

**Recreate**
- Give it a finished edit and the original footage. It finds where each shot came
  from and rebuilds the edit from the originals, without the text on top.
- Works out speed changes, reversed and mirrored clips, freeze-frames, crops,
  fades and glitch transitions.
- The original can be a whole film.
- Several edits of the same original can be done in one go.
- Check and fix every shot before rendering.

Everything else, from using it to building and signing it, is in
[android/README.md](android/README.md).

---

## Web version

Paste a link, pick a quality, and the file streams straight to your device. No
accounts, no database, and nothing is ever written to the server's disk. The
rest of this page is about this version.

### How it works

`POST /api/resolve` runs `yt_dlp.YoutubeDL().extract_info(url, download=False)`
and returns a de-duplicated list of qualities. `POST /api/prepare`
checks that the chosen one can be sent, and `GET /api/download` sends it. Both
re-derive that same list and match the requested format id against it. The file
takes one of two paths:

| Path | When | Server cost |
|---|---|---|
| **Direct** | one stream already carries video+audio over http(s) | proxy only, upstream `Content-Length` forwarded |
| **ffmpeg** | video and audio are separate (most 1080p), or the source is HLS/DASH | `-c copy` into fragmented MP4 on `pipe:1` |

Both are true streams. Memory use is bounded by the 256 KB chunk size, not by
video length, and the first bytes reach your phone within a second or two.

---

### Running it locally

**Backend** (Python 3.10+, ffmpeg on `PATH`):

```bash
cd backend
python -m venv .venv && source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements-dev.txt
cp .env.example .env
uvicorn app.main:app --reload --port 8000
```

**Frontend** (Node 20.19+):

```bash
cd frontend
npm install
cp .env.example .env.local     # VITE_API_BASE=http://127.0.0.1:8000
npm run dev                    # http://localhost:5173
```

**Tests:**

```bash
cd backend && python -m pytest
cd frontend && npm test             # the site list matches the backend's
```

The Python suite is fully offline — yt-dlp is stubbed. The ffmpeg integration
tests generate their own media and serve it from a local HTTP server; they skip
automatically if ffmpeg isn't installed.

---

### Deploying

Frontend on Netlify, backend on Azure Container Apps. Set up once in this
order; after that, every push to `main` redeploys whatever changed.

#### 1. Frontend on Netlify

1. **Add new site → Import an existing project → GitHub**, pick this repo.
2. Set **Base directory** to `frontend`. `frontend/netlify.toml` supplies the
   build command and publish directory.
3. Deploy, and note the site URL (e.g. `https://your-app.netlify.app`).

#### 2. Backend on Azure Container Apps

1. Open [Azure Cloud Shell](https://shell.azure.com) (Bash) and run, with your
   Netlify URL:

   ```bash
   curl -fsSL https://raw.githubusercontent.com/vikas-kumawatt/AnyDown/main/deploy/azure-setup.sh \
     | bash -s -- https://your-app.netlify.app
   ```

   It creates the `anydown` resource group and a Container App that scales to
   zero (0.5 vCPU / 1 GiB, one replica at most), and lets this repository's
   `main` branch deploy to it through OIDC — no Azure password is stored
   anywhere. It prints three IDs and two Netlify values.
2. Add the three IDs as GitHub repository **variables** (not secrets):
   **Settings → Secrets and variables → Actions → Variables**:
   `AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, `AZURE_SUBSCRIPTION_ID`.
3. **Actions → Backend → Azure → Run workflow.** The first run builds the image
   and then stops, asking you to make the `anydown-api` package public: Azure
   pulls it anonymously. Do that once (the error links to the setting), then
   re-run.
4. In Netlify, set **`VITE_API_BASE`** and **`VITE_APP_KEY`** to the printed
   values, then **Deploys → Trigger deploy**.

The app key stops casual use of the API by anyone who finds its URL. It isn't
a secret from visitors to the site, which has to send it.

Cost: the Container Apps free grant (180,000 vCPU-seconds a month) covers
personal use, and scaled to zero it bills nothing while idle, at the price of a
few seconds' cold start on the first request. Downloads are proxied through the
server, so their bandwidth counts as Azure egress.

Docker is used rather than a native Python runtime because those ship no
ffmpeg — merged 1080p downloads would silently fall back to 360p/720p forever.
For the same reason, App Service's free tier, which can't run custom
containers, isn't an option.

<details>
<summary>Other hosts</summary>

##### Render (the previous host)

1. Push this repo to GitHub.
2. In Render: **New → Blueprint**, point it at the repo. `render.yaml` defines
   a free-tier Docker web service.
3. Set `APP_CORS_ORIGINS` to your Netlify URL once the frontend is live
   (e.g. `https://your-app.netlify.app`). Never `*`.

Docker is used rather than Render's native Python runtime because that runtime
has no ffmpeg and no way to add it — merged 1080p downloads would silently fall
back to 360p/720p forever.

<details>
<summary>Native Python runtime instead (no Docker)</summary>

Replace the service block in `render.yaml` with:

```yaml
    runtime: python
    rootDir: backend
    buildCommand: |
      pip install -r requirements.txt
      curl -sL https://johnvansickle.com/ffmpeg/releases/ffmpeg-release-amd64-static.tar.xz \
        | tar -xJ --strip-components=1 --wildcards '*/ffmpeg'
    startCommand: uvicorn app.main:app --host 0.0.0.0 --port $PORT --workers 1 --timeout-keep-alive 75
    envVars:
      - key: APP_FFMPEG_PATH
        value: ./ffmpeg
```

This depends on a third-party download staying available at build time, which
is why it isn't the default.
</details>

</details>

`robots.txt` and an `X-Robots-Tag` header keep the site out of search indexes.
Bookmark the URL and don't share it.

---

### Configuration

All backend settings are `APP_`-prefixed environment variables (see
`backend/.env.example`). The ones worth knowing:

| Variable | Default | Notes |
|---|---|---|
| `APP_CORS_ORIGINS` | localhost dev ports | Comma-separated exact origins |
| `APP_RATE_LIMITS` | `10/minute,100/day` | Per client IP |
| `APP_TRUSTED_PROXIES` | `1` | Proxies in front of the app, so the limits go by the address the outermost one saw. `0` ignores `X-Forwarded-For` |
| `APP_MAX_MERGE_BYTES` | `209715200` | Downloads that need ffmpeg and are bigger get the best quality that fits, and the page says so |
| `APP_MAX_CONCURRENT_DOWNLOADS` | `2` | Extra requests get `503 BUSY` |
| `APP_MAX_CONCURRENT_READS` | `4` | Links read at once. More wait a few seconds, then get `503 BUSY` |
| `APP_READ_LIMIT` | `75` | Seconds a link may take to read before the page is told to try again |
| `APP_PROXY` | unset | `http://host:port` to send all links and media through, for sites that block the server's network |
| `APP_STALL_TIMEOUT` | `60` | Seconds a source may send nothing before its download is dropped |
| `APP_APP_KEY` | unset | Optional shared secret, see below |

#### Optional shared secret

There's no auth by design. If the URL leaks and rate limiting isn't enough, set
`APP_APP_KEY` on the backend and `VITE_APP_KEY` to the same value on Netlify.
The Azure setup script already does the first and prints the second. The
frontend then sends it as `X-App-Key`. It's a password baked into a static
site — a speed bump for bots, not real access control.

---

### Why it's built this way

**ffmpeg gets addresses, or pipes, never files.** A merge hands ffmpeg both streams
and reads the result from `pipe:1`, so the data passes through once and never
touches disk. Streams a site only serves fast in pieces, and DASH ones, are fetched
by the app and fed to ffmpeg through pipes.

**`/api/download` is a GET.** Only a plain navigation hands a file to the browser's
own download manager. Fetching it in the page would hold the whole video in the
browser's memory first. The price is that the page can't see it fail, so it asks
`POST /api/prepare` first: that answers with the error, or with the quality
that will be sent.

**The size limit guards bandwidth and timeouts, not memory.** Memory stays around the
chunk size whether a video is 5 MB or 5 GB.

**Everything goes out through one door.** Links come from strangers, and can lead or
redirect to addresses inside the server's own network. `app/gate.py` is a small
local proxy that the app, yt-dlp and ffmpeg all connect through, and it only
connects to public addresses. With `APP_PROXY` set, everything goes through that
proxy instead, and it decides.

Smaller notes: merged output is *fragmented* MP4 (`frag_keyframe+empty_moov`),
since a normal MP4 writes its index at the end and can't be streamed; VP9/Opus
sources produce `.mkv` because MP4 can't hold them reliably; and HLS sources
route through ffmpeg even when a single stream carries both tracks, because a
playlist can't be fetched with a plain GET.

---

### Maintenance

Extractors break when platforms change — this is the expected failure mode, not
a bug in this app. When something stops resolving:

merge the newest yt-dlp pull request; Dependabot opens one every week there's a new
version. To do it by hand, raise the version in `backend/requirements.in`, run the
two `uv` commands at the top of that file, and merge that. `GET /api/health`
reports the running yt-dlp and ffmpeg versions, and the commit it was built from.

The logs name the sites that were asked, never the addresses.

Instagram, Facebook, Snapchat and Threads are best-effort. Most of their
content needs a logged-in session, and this app deliberately doesn't support
cookies, so those links will often return `PRIVATE_CONTENT`. That's the
designed boundary, not a failure.

---

## Licence

AnyDown's own code is under the [GNU General Public License 3.0](LICENSE). You
can use, change and share it. If you share a version of it, share its code too,
under the same licence. The section below is about what you download with it.

---

## Legal

Personal use only, on content you have the right to download. Most platforms'
terms prohibit this regardless of intent. Don't run the web version as a public
service, and don't redistribute what you download. No DRM-protected content is
supported and none should be attempted.

The Android app contains other people's work, some of it under the GNU General
Public License 3.0. Who made what, under which terms, is in
[the notices](android/app/src/main/assets/licences/NOTICES.txt), and in the app
under **Licences** at the bottom of the home screen.
