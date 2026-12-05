# Local deltas

Every intentional difference between the vendored engine and upstream
morphe-desktop, as a patch file. `scripts/sync-morphe-engine.sh` re-applies
each one after copying fresh upstream files, so a re-sync doesn't silently
revert our fixes.

Paths inside the patches are relative to the engine directory (`a/PatchEngine.kt`,
not `a/morphe-fdroid-server/.../PatchEngine.kt`) — the script supplies the rest
with `git apply --directory=`.

## Current deltas

| File | What it changes | Why |
| --- | --- | --- |
| `0003-caller-version-filter.patch` | `PatchEngine.Config` gains an optional `versionFilter`; when set, `isPatchCompatible` asks it whether a patch supports the APK's version instead of calling morphe-patcher's `Patch.supports()`. Upstream's package/form-factor check (`Patch.appliesTo`) still runs first | Since v2.6 upstream defers to `Patch.supports()`, which ignores `isExperimental` - an experimental-only version always counts as supported. (Before v2.6 the old `supportedVersionsFor()` had the opposite bug: it dropped `AppTarget(version = null)` and skipped every unlisted version.) The server lets each attachment opt into experimental versions, so it passes `supportsAppVersion` from `app.fdroidserver.patching`. |
| `0004-logger-through-jul.patch` | `util/Logger.kt` emits every record through `java.util.logging` instead of `println`/`System.err`, and `installJulBridge()` becomes a no-op | This process's output belongs to logback, which `LoggingBridge` feeds from JUL - the same pipe morphe-patcher's records already take. Printing directly would put the engine's output outside `LOG_LEVEL` and the shared format, and upstream's bridge would hijack `app.morphe`'s JUL handlers (cutting the patcher out, and looping this logger back into itself). |
| `0005-form-factors-without-catalog.patch` | `PatchEngine` resolves a history record's form factor with a private copy of `SupportedAppCatalog.extractFormFactors` instead of calling the catalog | `SupportedAppCatalog` is the desktop app's patch-browsing layer; importing it drags in `PatchMetadata`, `SupportedApp`, `PatchOption` and `DownloadUrlResolver`, which needs the desktop-only `MorpheConstants`. The function itself is eight lines over `Patch.compatibility`. Generated against upstream with `0003` already applied, since both touch `PatchEngine.kt`. |
| `0006-loader-without-catalog-metadata.patch` | `MultiSourceLoader`'s parse cache keeps only the parsed patches; upstream's `PatchMetadata` conversion (`Parsed.metadata`, `metadataOf`, `cachedMetadata`) is removed | Added upstream in v2.4.0 for the desktop app's patch-browsing screens, through `SupportedAppCatalog.toMetadata` - the same catalog `0005` keeps out. Nothing in this server calls either function. |

The numbering is historical - `0001` and `0002` were deleted at the v1.20.0
sync because upstream adopted both:

- `0001-filter-on-versionName.patch` filtered compatibility on
  `packageMetadata.versionName` rather than `versionCode`. Upstream now reads
  `versionName` itself, and `Result.packageVersion` carries the name.
- `0002-pr-source-without-gui-config.patch` cut the desktop GUI's
  `ConfigRepository` (and Koin) out of the pull request source's GitHub PAT
  lookup. Upstream moved that lookup into the engine's own
  `EngineConfigRepository` behind an injectable `patProvider`, with the same
  `GITHUB_TOKEN` / `GH_TOKEN` fallback.

## Adding one

Make the change in the engine file, then capture it against the upstream file
at the tag in `../FORK_INFO`:

```bash
git clone --depth 1 --branch "$(awk '/^Tag:/ {print $2}' ../FORK_INFO)" \
  https://github.com/MorpheApp/morphe-desktop /tmp/md
diff -u /tmp/md/src/main/kotlin/app/morphe/engine/PatchEngine.kt PatchEngine.kt \
  | sed -e '1s|^--- .*|--- a/PatchEngine.kt|' -e '2s|^+++ .*|+++ b/PatchEngine.kt|' \
  > 000N-short-name.patch
```

Then add a row above, and a line to the "Local deltas from upstream" list in
`../README.md`. Verify it round-trips before committing:

```bash
scripts/sync-morphe-engine.sh "$(awk '/^Tag:/ {print $2}' ../FORK_INFO)"
```

That re-copies upstream and re-applies every patch. A clean round-trip leaves
the engine files unchanged in `git status` — if a `.kt` file shows up as
modified, the patch doesn't reproduce what's actually in the tree.

## Statuses the sync reports

| Status | Meaning |
| --- | --- |
| `clean` | every patch applied exactly |
| `fuzzy` | a patch applied only with reduced context — upstream moved the surrounding lines; check it landed where intended |
| `obsolete` | upstream now contains the change themselves — delete the patch file |
| `failed` | a patch did not apply — re-apply by hand before merging |

## Keep this small

Each delta is a merge conflict waiting to happen. Prefer working *around* the
engine in `app.fdroidserver.patching` over editing it, and reserve patches here
for cases where upstream's behaviour is genuinely wrong for unattended
server-side patching. Better still, send the fix upstream and delete the patch
when it lands.
