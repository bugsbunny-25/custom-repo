# F-Droid Repository Server with GitHub Auto-Updates

A Docker-based F-Droid repository server that automatically monitors GitHub releases for APK files and serves them through a custom F-Droid repository.

## Features

- 🔄 Automatic monitoring of GitHub releases for APK files
- 🩹 Patches APKs with Morphe using the official desktop app's engine, and
  auto-updates `.mpp` patch bundles from GitHub or GitLab
- 📦 Serves a complete F-Droid repository
- 🕐 Configurable update interval
- 🔐 Support for private repos via GitHub tokens
- 📊 Logging and health checks
- 🐳 Easy Docker deployment

## Quick Start

### 1. Configuration storage

All configuration lives in a SQLite database (no `config.yml` to hand-edit
anymore). `DB_PATH` is the *directory* the database lives in - the app
creates `app.db` inside it automatically if it doesn't exist yet:

- In the Docker image, `DB_PATH` defaults to `/app/db`, and
  `docker-compose.yml` mounts `${CONFIG_FOLDER}/db` there so it survives
  container recreation.
- For local/dev runs outside Docker, set `DB_PATH` to something like `./data`
  so you don't need the container's `/app` layout.

On first launch, open the admin UI at `/admin` and complete the one-time
setup form (repo name, description, and URL - the URL can't be changed
afterward, since existing F-Droid clients would be pointed at the old one).
GitHub repos and patch targets start out empty; add them from the GitHub apps and
Patched apps pages, and adjust every other setting (update interval, GitHub
token, defaults for new repos, etc.) from the **Settings** page.

### 2. Build and Run

Building the image compiles the Kotlin app, which depends on the
[morphe-patcher](https://github.com/MorpheApp/morphe-patcher) library.
morphe-patcher is published to GitHub Packages, which requires an
authenticated request even to download a public package — so building
locally needs a GitHub token (any account's token works; it does not need
any special access to `MorpheApp/morphe-patcher`, just needs to be a valid,
authenticated GitHub identity):

```bash
# Build the Docker image (BuildKit secret keeps the token out of image layers)
DOCKER_BUILDKIT=1 docker build \
  --secret id=github_token,env=GITHUB_TOKEN \
  --build-arg GITHUB_ACTOR=<your-github-username> \
  -t custom-repo .

# Start the container
docker-compose up -d

# Check logs
docker-compose logs -f
```

(CI builds via `.github/workflows/docker-publish.yml` use the workflow's own
`secrets.GITHUB_TOKEN`/`github.actor` automatically — no setup needed there.)

Apple's `container` CLI works with the same command — its builder supports
`--mount=type=secret` as of 1.7, so the separate `local.Dockerfile` that used
to exist for it (passing the token as a plain build arg) is gone:

```bash
container build \
  --secret id=github_token,env=GITHUB_TOKEN \
  --build-arg GITHUB_ACTOR=<your-github-username> \
  -t custom-repo .
```

To check a built image before shipping it:

```bash
./scripts/smoke-test.sh custom-repo
```

That verifies the things that break silently — that `jar`, `jarsigner`,
`keytool` and `apksigner` are all present, that `fdroid init` and
`fdroid update` actually produce and sign all three index formats, and that
the keystores are *not* reachable over HTTP. Pass
`--data /path/to/a/copy/of/srv/fdroid` to also assert the regenerated index
is signed by the same key as the one already there. CI runs it on every pull
request.

The repository will be available at `http://localhost:8080`

### 3. Configure Your Nginx Reverse Proxy

Add this to your nginx configuration:

```nginx
server {
    listen 80;
    server_name fdroid.yourdomain.com;  # Change this
    
    location / {
        proxy_pass http://localhost:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        
        # Increase timeout for large APK downloads
        proxy_read_timeout 300s;
        proxy_connect_timeout 75s;
    }
}
```

For HTTPS (recommended):

```nginx
server {
    listen 443 ssl http2;
    server_name fdroid.yourdomain.com;
    
    ssl_certificate /path/to/cert.pem;
    ssl_certificate_key /path/to/key.pem;
    
    location / {
        proxy_pass http://localhost:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        
        proxy_read_timeout 300s;
        proxy_connect_timeout 75s;
    }
}

server {
    listen 80;
    server_name fdroid.yourdomain.com;
    return 301 https://$server_name$request_uri;
}
```

Then reload nginx:

```bash
sudo nginx -t
sudo systemctl reload nginx
```

### 4. Add Repository to F-Droid Client

1. Open F-Droid app on your Android device
2. Go to Settings → Repositories
3. Tap the "+" button
4. Enter your repository URL: `https://fdroid.yourdomain.com/repo`
5. Tap "Add"

The repository will sync and your apps will appear in F-Droid!

## APK Patching (Morphe + APKMirror)

The admin UI at `/admin` has a sidebar with **GitHub apps**, **Patched apps**,
**Patched TV apps**, and **Settings** pages:

- **GitHub apps** — the original flow described above (monitors GitHub releases).
- **Patched apps** — a separate pipeline that watches APKMirror app pages for new
  versions, and when a version matches a patch attached to that app, downloads
  the APK, patches it with Morphe, and publishes the result to its own F-Droid
  repo served at `/patched/repo` (add it as a second repo URL in the F-Droid
  client). Only the newest **3 versions** per (app, patch) pair are kept —
  older ones are deleted automatically.
- **Patched TV apps** — the same pipeline as **Patched apps**, but fully independent:
  its own patch library, app targets, attachments, and processed-version
  history, published to its own repo at `/patched-tv/repo` and signed with its
  own keystore. It exists because mobile and TV builds of the same app usually
  share a package name, so patched mobile and TV APKs can't both live in the
  `/patched/repo` repo without colliding — add `/patched-tv/repo` as a third
  repo URL in the F-Droid client for TV builds.

The whole server (admin UI, GitHub release checker, APKMirror scraper, and
patch pipeline) is a single Kotlin/JVM application
(`morphe-fdroid-server/`) — there's no external Morphe CLI process, no
command templates, and no jars to auto-download. `fdroidserver` (the `fdroid`
CLI) is the only remaining Python dependency, used only to generate/sign the
repo index.

Everything Morphe-specific — applying patches to an APK, and fetching patch
bundles from GitHub and GitLab — is done by the **engine from the official
[Morphe desktop app](https://github.com/MorpheApp/morphe-desktop)**, vendored
into this repo at
[`morphe-fdroid-server/app/src/main/kotlin/app/morphe/engine/`](morphe-fdroid-server/app/src/main/kotlin/app/morphe/engine/)
(morphe-desktop ships no library artifact to depend on; see that directory's
`README.md` for what was taken, what was left behind, and how to re-sync). So
this server patches the way the desktop app patches: the same bundle merging,
the same compatibility filtering, the same option handling, the same signing
fallback, and the same remote-source endpoints. It calls
[morphe-patcher](https://github.com/MorpheApp/morphe-patcher) through that
engine, pinned to the version morphe-desktop itself pins.

### APK bundles (.apkm/.xapk/.apks)

Some apps (usually large ones) are only published on APKMirror as a bundle
(`base.apk` plus split APKs) rather than a single installable `.apk`. When a
patch target's download turns out to be a bundle, morphe-patcher's
`ApkMerger` merges **all** the splits it contains into one installable APK
before patching — there's no per-arch/density/language selection to
configure. If APKMirror also offers a plain `.apk` for that version, it's
preferred over the bundle.

### Patch library

`.mpp` patch files are managed in a **library**, separate from the apps that
use them: upload a patch once on the Patched apps page's "Patch library" section,
then attach it to any number of apps in "Patched Apps" (each attachment has
its own supported-version list). Re-uploading a patch's content via "Update"
replaces the file for every app using it, invalidates their cached results,
and resets any per-app sub-patch/option overrides, so the next check
re-patches with the new version's defaults.

Each library patch also has a **"See what it patches"** menu entry that inspects the
`.mpp` file directly (loading it through the engine's patch bundle loader,
the same way the desktop app does) and shows, for every
individual patch inside it, its name/description and which app package(s)
and version(s) it supports (a single `.mpp` can bundle multiple named
patches with different compatible packages, like a ReVanced patch bundle).
This is read live from the file each time — nothing is cached.

### Auto-updating patches from GitHub or GitLab

Instead of uploading a new `.mpp` by hand every time one is cut, a library
entry can be pointed at the repo that publishes it. Set **Patch source** on
the entry to a repo URL — `https://github.com/owner/repo` or
`https://gitlab.com/owner/repo` — and the server keeps it up to date on the
same schedule as the patch checks. An entry with a source and no file yet is
valid: the first check downloads it.

Both providers are handled by the vendored engine's own remote-source code,
so this matches the desktop app exactly:

- The latest version is resolved from the repo's `patches-bundle.json` on the
  raw CDN first (`main` for stable, `dev` when **Include pre-releases** is
  ticked), which costs nothing against either provider's rate-limited release
  API. Repos that don't publish that manifest fall back to the release list,
  where drafts are always skipped and pre-releases are skipped unless the
  entry opted in.
- A release carrying several `.mpp` assets (some repos keep older ones
  alongside the current one) is resolved by matching the release tag, falling
  back to the first asset with a warning in the logs.
- A bundle built against a **newer morphe-patcher than this server ships** is
  refused before it replaces the working one, with the same "needs patcher X,
  this build ships Y" message the desktop app shows — rather than being
  installed and turning every later patch run into a link error.

Importing a new `.mpp` keeps each app's sub-patch/option overrides and its
patched-version history (unlike a manual re-upload); the newer bundle version
alone is what makes the next check re-patch the app's newest version - see
below. **"Check for update"** on an entry runs the check immediately.

### When an app is (re-)patched

For each app/patch attachment, the newest published **(app version, patch
bundle version)** pair is remembered, and a scheduled check only patches
again when one of them moves up:

- a listed app version newer than the stored one is patched (the highest
  qualifying version, not whichever the feed lists first);
- the stored app version is re-patched once when the attachment's patch
  bundle version goes up;
- nothing older than the stored app version is picked, even if APKMirror
  re-lists it. Pinned `supported_versions` are the exception: each pinned
  version is patched once per bundle version;
- a version skipped because it can't run on arm64-v8a stays skipped (delete
  its entry to retry);
- a failed attempt is retried after 6 hours, or straight away with
  **Patch Now**, instead of re-downloading the APK on every check. A failed
  re-patch never touches the APK already published for that version, and a
  run where no patch applied publishes nothing;
- a patch bundle source never moves an entry to an older release (for
  example a `dev` manifest that lags behind a stable release);
- a build whose APK is gone from the repo is made again.

APKMirror's feed only lists an app's newest ~10 releases. A supported version
that is older than that is looked up on its own APKMirror release page, then
in APKPure's list if the target has an APKPure URL.

Without pinned versions, the versions a bundle supports are the ones most of
its enabled patches declare for the app. A patch that runs on any version,
like a branding patch, doesn't widen that list. With **include experimental
versions** on, any version is accepted when most of the patches accept any
version experimentally. A `*` or glob pattern (`20.40.*`) doesn't match the
app's own alpha/beta builds; pin a beta exactly to patch it. A published
version that the bundle only supports experimentally keeps getting new bundle
versions with the option off, since no older version is offered in its place.

### How updates reach F-Droid clients

A client offers an update only when an APK's **version code** goes up, so the
server assigns it, for every app and bundle:

- the app's own code is kept when it is higher than what was published before;
- otherwise, as when the same app version is patched with a newer bundle, the
  build gets the next free code;
- "disable Play Store updates" patches set the highest code Android has, which
  nothing can update. Those builds get one above Google Play's limit instead,
  so Play still has no update for them and later builds can go higher;
- an older app version stays below a newer published one, because Android
  would otherwise install it over the newer version's data.

The version *name* is never changed. The app and bundle version of each build
are listed in the admin UI.

Builds published with the highest code before this existed are removed from the
repo when the app is next patched. **A device that has one installed needs one
uninstall and reinstall of that app**; after that it updates normally.

Patched APKs also declare Android 7.0 (API 24) as their minimum if the app
supported less: their signature scheme needs it, and `fdroid update` would
otherwise archive them as badly signed. If an index update fails, the next
check repeats it.

The GitHub token from the Settings page (the same one the GitHub apps page uses)
raises the rate limit for GitHub-hosted sources. It is attached to GitHub
hosts only, never to GitLab.

### Per-app sub-patch and option overrides

A `.mpp` file can bundle several named sub-patches, each individually
enabled or disabled by default, and each with its own configurable options
(with default values) — think ReVanced's "Custom branding", "Hide ads", etc.
On a Patch Target's **"Patches"** button, each attached patch has a
**"Configure"** button showing every sub-patch the `.mpp` contains, its
default enabled/disabled state, and its options with their default values.
You can:

- Tick/untick a sub-patch to force it on or off, away from the `.mpp`'s own
  default.
- Type a value into an option field to override its default (leave it
  matching the shown default, or empty, to just use the `.mpp`'s value).

Only the fields you actually change are saved as overrides
(`patch_selection` / `option_overrides` on that attachment in the database);
everything else keeps following the `.mpp`'s own defaults. These overrides
are applied in-process: the selection becomes the engine's enabled/disabled
patch sets, and each option string is converted to the option's real declared
type before being handed to morphe-patcher's own `setOptions` — no shell
flags involved.

Note that the engine also filters patches by **app version**: a sub-patch
that declares support for specific versions of the target app is skipped for
other versions, exactly as it is in the desktop app. When the version was
chosen deliberately — a pinned `supported_versions` entry, or the "Patch a
specific version" menu entry — it is patched even if no enabled sub-patch
lists it. If some do list it, only the sub-patches that support it run, so a
bundle with separate sets for old and new app versions (Piko's old X and
"NewX" patches, say) doesn't fail on the set meant for another version.

### Setting it up

1. **Upload a patch** in the Patched apps page's Patch library: an id, display
   name, the `.mpp` file, and an optional version label. Or skip the file and
   set a **Patch source** URL instead (see above) to have it downloaded and
   kept up to date automatically.

2. **Add a patch target**: a display name, the APKMirror app page URL, and
   (optionally) the expected package name.

3. **Attach the patch to the target** via its "Patches" button, specifying
   which app version(s) it supports (comma-separated, or `*` for any
   version). The same library patch can be attached to multiple app targets.
   **Leave the versions field empty** to instead read supported versions
   straight from the `.mpp` file itself, filtered to the target's
   `package_name` — useful when you don't want to duplicate a patch's own
   compatibility info into the config. The versions most enabled sub-patches
   support are used; if the bundle has a separate set of sub-patches for
   newer versions, that set's versions are used instead.

4. The patch scheduler polls on the same interval as the GitHub checker
   (override with `patch_check_interval` on the Settings page) — each cycle it
   checks every patch target's APKMirror page. When it finds a version
   matching an attached patch that hasn't been processed yet, it downloads,
   merges (if it's a bundle), patches, signs, and updates the
   `/patched/repo` index. The **Patched TV apps** page runs the exact same steps on
   its own schedule against its own independent patch library/targets,
   updating `/patched-tv/repo` instead.

5. To patch one specific version right away instead of waiting on the
   scheduler, use a patch target's **"Patch a specific version"** menu entry (under the "⋯" button) and
   fill in the version number and the APKMirror **version page** URL (not the
   app's general listing page). The version number is typed in rather than
   scraped off the page, since APKMirror version strings don't follow one
   consistent format across apps (dates, build numbers, "beta"/"rc" suffixes,
   etc.). It downloads and patches that version with every patch attached to
   the target, regardless of the attachments' configured
   `supported_versions` — this is treated as an explicit request that
   overrides the normal version matching.

### Caveats

- **APKMirror has no official API.** New versions are discovered by scraping
  its HTML pages, which is fragile (breaks if APKMirror changes markup) and
  against APKMirror's Terms of Service. Proceed at your own risk.
- Logs for this pipeline are part of the main app process's logs (`docker
  exec fdroid-repo tail -f /var/log/supervisor/fdroid-server.log` or
  `docker-compose logs -f`).

## Memory and resource limits

Both JVMs are now **explicitly capped** (they used to run with no resource
flags at all), and the always-on process no longer has to be big enough for a
patch run. All numbers below are measured, not estimated.

### Two JVMs, two very different jobs

| | admin server | patch worker |
| --- | --- | --- |
| lifetime | the container's | one patch job (~2-3 min) |
| work | admin UI, schedulers, DB, HTML scraping | download, bundle merge, decompile/patch/rebuild/sign |
| heap cap | `-Xmx256m` (`SERVER_JVM_XMX`) | `-Xmx1536m` (`PATCH_WORKER_XMX`) |
| measured | **~151 MiB anon, flat** | **up to ~1.76 GiB RSS** |

The split is deliberate (see `PatchWorker.kt`): the memory-spiky work runs in a
short-lived child JVM, so its peak is returned to the OS the moment the job
ends instead of sitting in the long-running process for the container's life.

The caps are applied as **command-line flags** in `docker-entrypoint.sh`, not
via `JAVA_TOOL_OPTIONS` or the environment. That is not a style preference: the
worker is spawned with `ProcessBuilder` and inherits the environment, so an
environment-level `-Xmx` would clamp patch runs to the server's tiny heap and
break them. Flags on the command line are the only way the two can differ.

Measured idle for the always-on container, 45 s after start, read from its own
cgroup:

| | |
| --- | --- |
| `anon` (real working set) | **151 MiB** |
| `file` (page cache, reclaimable) | 135 MiB |
| `memory.current` (both) | 290 MiB |

That is down from **~510 MiB** before this change (the admin JVM alone was
~497 MiB RSS). Most of the saving is `-Xmx256m` plus `-XX:MaxMetaspaceSize`
and `-Xss`, which were previously unbounded, plus dropping supervisord.

### The trap this used to have, and why it is mostly gone

With no `-Xmx`, a JVM sets its max heap to **25% of the memory it can see**
(`MaxRAMPercentage` defaults to 25), and in a container that is the cgroup
limit. So `mem_limit: 1g` did not give the patcher 1 GiB - it gave it a
**256 MiB heap**, and the run died of `OutOfMemoryError` while the container
still had ~140 MiB free.

Now that both heaps are set explicitly, the container limit no longer doubles
as the heap setting. It still has to be **larger than the worker's resident
peak**, which is the number that matters:

### Measurements

YouTube 21.36.45 (~150 MiB input, 217 MiB signed output), 81 patches applied,
`morphe-patches` v1.42.0, arm64, 4 CPUs. Sampled every 2s. These were taken
with no `-Xmx` on the worker, which is why the heap column varies - they are
still the authoritative figures for how much a YouTube-class run costs.

| `mem_limit` | worker max heap | result | cgroup peak | worker RSS peak |
| --- | --- | --- | --- | --- |
| none / 4 GiB | 1024 MiB | works | 3325 MiB | 1759 MiB |
| 2 GiB | 512 MiB | works | 1942 MiB | 1030 MiB |
| 1.5 GiB | 384 MiB | **fails** - JVM heap OOM (exit 1) | 1490 MiB | 1239 MiB |
| 1 GiB | 256 MiB | **fails** - JVM heap OOM (exit 1) | 860 MiB | - |
| 1.5 GiB | 887 MiB (55%) | **fails** - kernel OOM kill (exit 137) | 1536 MiB (= limit) | - |

Two things to read carefully:

- **`memory.current` overstates demand.** The 3325 MiB peak at a 4 GiB limit is
  mostly page cache from writing a 217 MiB APK and re-packing 15,938 archive
  entries; it is reclaimable. Anonymous memory right after the run was 309 MiB.
  A container sitting near its limit is not necessarily in trouble.
- **Smaller apps are far cheaper.** The same pipeline on a 33 MiB APK with two
  patches peaks in the low hundreds of MiB. These numbers are the ceiling for a
  YouTube-class app, not the typical cost.

### Recommendations

- **All-in-one (the default, `RUN_SCHEDULERS` unset):** `mem_limit: 2500m`.
  This container spawns the patch worker, so it must clear the worker's
  ~1.76 GiB peak. **Do not go below 2 GiB** if you patch YouTube-class apps.
- **Split mode (`RUN_SCHEDULERS=false`):** `512m` for the server, which never
  patches anything, and `2500m` for the builder container.
- **Tuning the worker:** raise `PATCH_WORKER_XMX` if a big app OOMs, and raise
  `mem_limit` with it. The worker also now runs with
  `-XX:+ExitOnOutOfMemoryError`, so a heap-exhausted run dies immediately and
  reports, instead of thrashing until the 20-minute timeout while holding its
  peak.
- **Shrinking the server further:** `SERVER_JVM_XMX=192m` works, but the
  returns are small - at `-Xmx256m` the heap is already not the largest part
  of the footprint. Getting meaningfully below ~150 MiB means not running a
  JVM for the always-on half at all; see the note in
  `docs/integration-spec.md` section 6.

### Recognizing a too-small limit

The two failure modes look different and the log names both:

- `patch worker exited with code 1 without writing a response - check the
  worker's output above for OutOfMemoryError (the JVM's own heap, not the
  container limit)` - the **JVM heap** was too small. Raise
  `PATCH_WORKER_XMX` (and `mem_limit` to match); the container itself may look
  far from full.
- `patch worker exited with code 137 without writing a response - killed by
  SIGKILL, which normally means the container hit its memory limit` - the
  **container** ran out and the kernel killed the worker. Confirm with
  `cat /sys/fs/cgroup/memory.events` inside the container (`oom_kill` > 0).

Either way the job fails cleanly: no APK is published, nothing is recorded as
processed, and the next run retries the same version.

### Request timeouts

In **all-in-one** mode "Patch now" and "Patch specific version" are
synchronous, and a YouTube-class patch takes 2-3 minutes - longer than nginx's
`proxy_read_timeout`. The browser gets a **504 Gateway Time-out while the patch
continues and completes normally**. Watch the logs rather than the HTTP
response, and re-check the Patched Apps list afterwards.

In **split** mode this cannot happen: the button returns `202 Accepted`
immediately, having only written a request file, and the UI polls
`/api/builder/status` for progress.

## Roles: serving vs building

One image, two roles, selected by the container's command:

| Command | What it does |
| --- | --- |
| `server` (default `CMD`) | nginx serves the repo; the JVM serves `/admin` and `/api/`. Runs the GitHub/patch scheduler loops too, unless `RUN_SCHEDULERS=false`. |
| `builder run [--full\|--requests-only]` | One-shot: GitHub checks, patching, `fdroid update`, archive pruning, cleanup. Then exits. |

`RUN_SCHEDULERS` defaults to **true**, so the shipped behaviour is the
single-container setup this image has always had. That default is deliberate:
the image is pulled automatically by `podman auto-update`, and a new image must
not stop the repo publishing just because the host has not been given a builder
timer yet.

Setting `RUN_SCHEDULERS=false` splits the two. The server then holds no
scheduler loops, and the admin UI's "Patch now" / "Check now" buttons write a
request file into `/srv/fdroid/.requests/` instead of patching in-process; a
host-side systemd `.path` unit notices it and starts a builder container. The
app needs no container socket and no extra privileges for this — it only
writes a file. `docs/integration-spec.md` has the quadlets, the timer, and the
request/status file schemas.

Only one builder can run at a time: it takes an OS advisory lock
(`.status/builder.lock`) for the whole run, so a nightly timer firing while a
UI-triggered run is still going is safe — the second one exits 0 without doing
anything. Every step is idempotent, so a killed run can just be triggered
again.

### What is served

`nginx.conf` serves **only** these paths and returns 404 for everything else:

`/repo`, `/archive`, `/patched/repo`, `/patched/archive`, `/patched-tv/repo`,
`/patched-tv/archive`, `/icons`, `/admin`, `/api/`, `/health`; `/` redirects to
`/admin`.

This replaced a catch-all `location /` with `root /srv/fdroid` and
`autoindex on`, which served **every file in the repo data directory** —
including `keystore.p12`, `patched-keystore.jks`, `patched-tv-keystore.jks`,
and the `config.yml` that holds their passwords in plaintext. If you have an
older deployment of this image behind a public proxy, treat those keys as
exposed; `docs/integration-spec.md` section 0 has the check and the options.

The practical consequence of the allowlist: **a new public directory under
`/srv/fdroid` will not be served until it is added to `nginx.conf`.**

## Storage

`/srv/fdroid` grows in three places, and each is now bounded:

| Directory | Bounded by | Notes |
| --- | --- | --- |
| `repo/`, `patched/repo/`, `patched-tv/repo/` | `max_versions_per_app` (Settings page) | published APKs; clients download these |
| `archive/` and the per-channel archives | **`ARCHIVE_KEEP`** (default 3) | older versions rotated out of `repo/` by `archive_older` |
| `tmp/`, `patched/tmp/`, `patched-tv/tmp/` | deleted after every successful run | downloads, bundle merges, patch scratch |

`ARCHIVE_KEEP` keeps the newest N versions **per app** and deletes the rest,
then refreshes the index of any repo it changed. Set `ARCHIVE_KEEP=0` to
disable pruning entirely.

It identifies each file from **`archive/index-v1.json`**, not from the
filename. That matters here: GitHub release assets are stored as
`{releaseId}-{assetName}.apk` and patched builds as
`{targetId}__{patchId}__{version}.apk`, and neither carries a package name or
a version code. `fdroid update` builds the index by reading each APK, so it is
authoritative for any naming scheme. Two consequences worth knowing:

- **A fresh archive prunes nothing on its first pass.** Until `fdroid update`
  has written `archive/index-v1.json`, there is nothing to attribute the files
  to, and the prune logs that and deletes nothing rather than guessing.
- A file sitting in `archive/` that the index does not list is left alone and
  counted in the log — usually a leftover mid-write, or one added since the
  last index build.

Deleting archived versions is the one change here that clients can see: they
lose the ability to install versions older than the newest N from the archive
repo. Everything in there is a rebuildable published or patched build.

Intermediates are cleaned only after a **successful** run — on a failure they
are the evidence, and the already-downloaded APK makes the retry cheaper. Set
`KEEP_PREPARED_APKS=true` to keep the downloaded-APK cache if bandwidth is
scarcer than disk. Published APKs are never deleted by this cleanup; note that
`patched/` and `patched-tv/` are *repositories*, not scratch directories,
despite the names.

## Cloudflare and FlareSolverr

APKMirror and APKPure are both fronted by Cloudflare and both serve the
`Just a moment...` managed-challenge interstitial. A plain HTTP client cannot
execute that challenge's JavaScript, so there is no retry that clears it -
the only thing that does is a real browser. [FlareSolverr](https://github.com/FlareSolverr/FlareSolverr)
is that browser, run as a sidecar; set its URL on the Settings page
(`http://flaresolverr:8191/v1`) and it is used as a **last resort** when a
fetch comes back challenged.

"Last resort" is the intent, and it now holds. It did not before: a solve
returns both a `cf_clearance` cookie and the User-Agent the browser used, and
Cloudflare ties the cookie to that UA — FlareSolverr's own README says so —
but only the cookie was being kept. The clearance was therefore rejected on
the very next request, so *every* page fetch was challenged and *every* one
paid for a fresh headless-browser solve. On one real deployment that was
~1100 FlareSolverr calls a day and sustained CPU spikes on the sidecar. The
giveaway was that nothing looked broken: pages were returned, nothing errored.

What the client does now:

- **Adopts the solved User-Agent** along with the cookies, so one solve covers
  the whole clearance window instead of one request.
- **Reuses one browser session** (`sessions.create`, 60-minute TTL, named
  `custom-repo-<source>`). FlareSolverr otherwise launches and destroys Chrome
  per request, which is where the CPU goes. The name is stable rather than
  random so a patch worker — a separate, short-lived JVM — lands on the
  session the previous one already has clearance in. If FlareSolverr refuses
  sessions, it falls back to per-request browsers and logs it once.
- **Sends `disableMedia`**, skipping images, CSS and fonts. Nothing here
  parses them.
- **Skips the warm-up fetch** once clearance is held for that host. Each
  `getVersions` otherwise fetches the app page purely to look like a browser
  that navigated to the feed, which while challenged doubled the bill.

### How many calls to expect

Steady-state scraping is roughly:

```
2 fetches per getVersions  x  (watched apps x sources)  x  cycles per day
```

APKMirror is always consulted; APKPure only when a needed version is missing
from the APKMirror feed and the app has an APKPure URL. Mobile and TV sweep
independently. With clearance working, only a small fraction of those fetches
should reach FlareSolverr — roughly one per site per clearance window.

GitHub release checks do **not** use FlareSolverr at all; they go through the
GitHub API.

### Turning the load down further

- **Lengthen the patch interval.** Settings → "Check apps to patch every".
  It is in seconds, minimum 60, no maximum — `28800` is 8 hours. Leave it
  blank and it inherits the GitHub interval, which is probably not what you
  want; set it explicitly. The GitHub interval can stay short, since it costs
  FlareSolverr nothing.
- **Manual actions are unaffected** by the interval: "Patch now", "Patch all",
  "Patch specific version" and "Check now" are separate endpoints and always
  run on demand.
- Give FlareSolverr itself a CPU limit if the spikes matter more than
  latency — a slower solve is better than a starved host.

## Configuration Options

Everything below is configured from the admin UI at `/admin` (Settings page
for global options, GitHub apps page for per-repo options) - there is no
`config.yml` file anymore.

### Global settings (Settings page)

| Option | Description | Default |
|--------|-------------|---------|
| `repo_name` | Display name of your repository | Set during first-run setup; editable after |
| `repo_description` | Description shown in F-Droid | Set during first-run setup; editable after |
| `repo_url` | Public base URL your domain is served on (no path, e.g. `https://fdroid.example.com`) - `/repo`, `/patched/repo`, and `/patched-tv/repo` are appended automatically for the main, patched, and patched-TV F-Droid repos | Set during first-run setup; **locked** after |
| `update_interval` | Seconds between update checks | 3600 (1 hour) |
| `patch_check_interval` | Seconds between APKMirror patch checks (optional) | Falls back to `update_interval` |
| `github_token` | GitHub personal access token (optional) | "" |
| `apk_pattern` | Default regex used to match APK filenames | `.*\.apk$` |
| `max_versions_per_app` | Max APK versions to keep per app (0 = keep all) | 0 |
| `log_level` | Saved but not applied yet; logging follows the `LOG_LEVEL` environment variable | INFO |

### Defaults for new GitHub repos (Settings page)

Applied to a repo unless it overrides the value itself (GitHub apps page).

| Option | Description | Default |
|--------|-------------|---------|
| `include_prereleases` | Include pre-release versions (beta, alpha, RC) | true |
| `include_drafts` | Include draft releases (not recommended) | false |
| `max_releases` | Max releases to check | 5 |
| `enabled` | Enable/disable monitoring by default | true |

### GitHub Token

Without a token, you're limited to 60 API requests per hour. To increase this:

1. Go to https://github.com/settings/tokens
2. Generate a new token (classic)
3. Select scope: `public_repo` (for public repos only)
4. Paste it into the **GitHub token** field on the Settings page and save.

This increases your rate limit to 5,000 requests/hour.

### Release Types

**Stable Releases**: Regular releases marked as stable. Always included unless explicitly disabled.

**Pre-releases**: Releases marked as "pre-release" on GitHub:
- Beta versions (e.g., `v1.2.0-beta.1`)
- Release Candidates (e.g., `v1.2.0-rc.2`)
- Alpha versions (e.g., `v1.3.0-alpha`)
- Nightly builds (if tagged as pre-release)

**Draft Releases**: Unpublished releases still in draft status. Usually not recommended.

### Configuration Tips

1. **Start conservative**: Begin with a low `max_releases` and `include_prereleases` off
2. **Per-app tuning**: Override the GitHub apps page's defaults only for repos that need it
3. **Monitor disk usage**: Use `max_versions_per_app` if disk space is limited
4. **API rate limits**: More releases = more API calls. Watch your GitHub rate limit
5. **Disable unused repos**: Toggle `enabled` off instead of removing the repo

## Docker Compose Configuration

### Ports

Change the exposed port in `docker-compose.yml`:

```yaml
ports:
  - "8080:80"  # Change 8080 to your preferred port
```

### Volumes

`docker-compose.yml` uses host bind mounts under `${CONFIG_FOLDER}` (set that
env var, or edit the paths directly) for data persistence:
- `${CONFIG_FOLDER}/fdroid-data/` → `/srv/fdroid` — repo, patched-repo,
  patched-tv-repo, and metadata (everything the `fdroid` CLI manages)
- `${CONFIG_FOLDER}/db` → `/app/db` — the SQLite database (all settings,
  GitHub repos, patch library/targets, checked-release history). Small, and
  must be backed up.
- `${CONFIG_FOLDER}/keys` → `/keys` — keystores. Looked up here *first*, with
  a fallback to `/srv/fdroid`, so mounting it while empty changes nothing.
  This is what lets the small must-be-backed-up material live apart from the
  tens of GB of rebuildable APKs — see `docs/integration-spec.md`.
- `${CONFIG_FOLDER}/logs` → `/var/log` — nginx logs. The app's own log goes to
  the container's stdout now that supervisord is gone and the JVM is PID 1.

## Monitoring and Maintenance

### View Logs

```bash
# The app's log (it is PID 1, so this is the container log)
docker-compose logs -f fdroid-repo

# nginx
docker exec fdroid-repo tail -f /var/log/nginx/access.log
```

There is no `/var/log/supervisor/fdroid-server.log` any more: supervisord was
removed, the JVM is PID 1, and its log goes to the container's stdout. On the
homelab that means `podman logs fdroid-repo` or journald.

### Force Update Check

Both the GitHub and Patching schedulers run their first check immediately on
process startup, so restarting the container triggers an immediate check of
everything without waiting for the configured interval:

```bash
docker-compose restart
```

### Health Check

```bash
curl http://localhost:8080/health      # nginx
curl http://localhost:8080/api/health  # the JVM behind /admin and /api/
```

The container's own `HEALTHCHECK` probes **both**, deliberately: `/health` is a
static `return 200` from nginx and keeps answering while the JVM is wedged, so
on its own it cannot tell `podman auto-update` that an image is bad.

## Troubleshooting

### No APKs appearing

1. Check that GitHub repos have releases with APK files
2. Check logs: `docker-compose logs -f`
3. Verify GitHub token is valid (if using one)
4. Check API rate limits: https://api.github.com/rate_limit


