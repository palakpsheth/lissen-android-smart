# Release & Google Play Publishing

How fork builds are signed, released on GitHub and published to Google Play. Credentials never live in this repository; only their locations and GitHub secret names are documented here.

## Signing identities

| Identity | Signs | Where it lives |
| :--- | :--- | :--- |
| Play app signing key (Google-managed) | The final app served by Play | Google Play App Signing; no local copy |
| Play upload key | The AAB uploaded to Play | `~/.config/lissen/play-upload.jks` + `play-upload.env`; GitHub `PLAY_UPLOAD_*` secrets |
| Release APK key | GitHub Release APKs | GitHub `RELEASE_*` secrets |

- Certificate SHA-256: release APK `2B:9F:C9:81:...:82:8F`, Play upload `3D:4E:04:1D:...:5E:8D`.
- **Never replace the release APK key.** Android refuses updates signed by a different key, so rotating it breaks every existing sideload install.
- Play App Signing re-signs the app, so Play installs and GitHub APKs have different signatures. Users switching between the two sources must uninstall first.
- Back up the Play upload key and its password. If lost, Play Console can reset the upload key; the app signing key is Google-held.

## Pre-release upstream check (mandatory)

Before cutting any fork release or pushing a `v*` tag, **always check upstream first** and sync any new upstream commits via a merge-commit PR (`AGENTS.md §1`):

```bash
git fetch upstream && git log --oneline upstream/main ^HEAD
```

## GitHub Actions

`.github/workflows/release_smart.yml` runs on tag `v*` (e.g. `v1.13.12-smart.1`) or manually:

1. `lintKotlin` + JVM unit tests.
2. Signed APK with `RELEASE_*`; signed AAB with `PLAY_UPLOAD_*`.
3. GitHub Release containing the APK, the AAB and the R8 `mapping.txt`.
4. Play upload of the AAB to the `internal` track, then an API promotion of that release to closed testing (`alpha`), using `PLAY_SERVICE_ACCOUNT_JSON`. The GitHub release body is trimmed to Play's 500-character limit and attached as `en-US` release notes; the promotion carries them to `alpha`.

Secrets on `palakpsheth/lissen-android-smart`:

```
RELEASE_KEYSTORE_BASE64   RELEASE_STORE_PASSWORD   RELEASE_KEY_ALIAS   RELEASE_KEY_PASSWORD
PLAY_UPLOAD_KEYSTORE_BASE64   PLAY_UPLOAD_STORE_PASSWORD   PLAY_UPLOAD_KEY_ALIAS   PLAY_UPLOAD_KEY_PASSWORD
PLAY_SERVICE_ACCOUNT_JSON
```

`versionCode = upstreamVersionCode * 100 + forkPatch` (`app/build.gradle.kts`). Bump `forkPatch` for every Play upload; Play never accepts a reused `versionCode`. `1131201` (`1.13.12-smart.1`) is already on both the internal and closed tracks, so the next upload must be `1131202` or higher.

## Play Console

- App: `Lissen Smart`, package `com.triplicatebio.lissen`, free, English (US).
- Service account `play-publisher@lissen-smart-play.iam.gserviceaccount.com` (Cloud project `lissen-smart-play`) is invited under **Users and permissions** with app-level Admin. Its JSON key lives at `~/.config/lissen/play-service-account.json` (mode 600) and in the `PLAY_SERVICE_ACCOUNT_JSON` GitHub secret.
- **Current state (2026-12-19):** Play App Signing enrolled with a Google-managed app signing key; `1131201` live on `internal` and on closed testing (`alpha`, review approved); listing and App content declared; production access not yet requested.
- App content declarations are console-only: privacy policy URL, app access (demo server `https://demo.lissenapp.org/`, `demo`/`demo`), no ads, content rating, target audience (13+/18+, never under-13), data safety (no collection: no analytics, no ACRA, telemetry stays on device), the location/activity-recognition permission declaration (Smart Sleep only, on-device) and the foreground-service declarations (`dataSync`: network processing/other with a demo video; `mediaPlayback`: media playback with a demo video).
- Tracks: `internal` (up to 100 testers, no production-access requirement), `closed`, `production`.
- New personal accounts need 12 testers opted in continuously for 14 days in closed testing before applying for production access.
- Tester lists are managed in the console; the API cannot manage them.

## Local API use

The service account can drive the Play Developer API directly. Mint an `androidpublisher`-scoped token from the key (JWT bearer flow) instead of `gcloud auth print-access-token`, which only grants the cloud-platform scope:

```bash
KEY=~/.config/lissen/play-service-account.json
b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
NOW=$(date +%s)
HEADER=$(printf '{"alg":"RS256","typ":"JWT"}' | b64url)
CLAIMS=$(jq -cn --arg iss "$(jq -r .client_email "$KEY")" \
  --arg scope "https://www.googleapis.com/auth/androidpublisher" \
  --arg aud "https://oauth2.googleapis.com/token" \
  --argjson iat "$NOW" --argjson exp "$((NOW + 3600))" \
  '{iss:$iss,scope:$scope,aud:$aud,iat:$iat,exp:$exp}' | b64url)
SIG=$(printf '%s' "$HEADER.$CLAIMS" | openssl dgst -sha256 -sign <(jq -r .private_key "$KEY") | b64url)
TOKEN=$(curl -s -X POST https://oauth2.googleapis.com/token \
  --data-urlencode "grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer" \
  --data-urlencode "assertion=$HEADER.$CLAIMS.$SIG" | jq -r .access_token)
```

Then use `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/com.triplicatebio.lissen/edits` to create an edit, upload a bundle at `/upload/.../edits/{editId}/bundles?uploadType=media`, set a track release, and commit. An edit is transactional: deleting it discards everything in it.

## Native debug symbols

The release bundle contains native code from prebuilt dependencies, not from NDK code in this
repository: `libffmpegJNI.so` (`org.jellyfin.media3:media3-ffmpeg-decoder`), `libhoko_blur.so`
(`hoko-blur`) and `libandroidx.graphics.path.so` (`androidx.graphics:graphics-path`, pulled in by
Compose). Play shows this advisory when an App Bundle contains native code but no debug symbols:

> This App Bundle contains native code, and you've not uploaded debug symbols.

`app/build.gradle.kts` sets `ndk { debugSymbolLevel = "FULL" }` on the `release` build type (the
`minified` test variant inherits it). When a native library still carries debug metadata, AGP embeds
it in the AAB under `BUNDLE-METADATA/com.android.tools.build.debugsymbols/`, so Play reads it from
the bundle on upload and an AAB release needs no separate symbol upload. APK builds write
`app/build/outputs/native-debug-symbols/release/native-debug-symbols.zip` instead, for manual upload.

All three libraries currently ship already-stripped `.so` files, so AGP extracts nothing and neither
the bundle metadata nor the zip is produced. Verify with:

```bash
unzip -l app/build/outputs/bundle/release/app-release.aab | grep debugsymbols
file app/build/intermediates/merged_native_libs/release/mergeReleaseNativeLibs/out/lib/arm64-v8a/libffmpegJNI.so
# -> ... stripped
```

If a symbol file is still required (for example to clear the advisory on an already published
version), package the merged libraries so Play can resolve at least the dynamic symbols, then upload
them:

```bash
mkdir -p app/build/outputs/native-debug-symbols/release
(cd app/build/intermediates/merged_native_libs/release/mergeReleaseNativeLibs/out/lib && zip -qr - .) \
  > app/build/outputs/native-debug-symbols/release/native-debug-symbols.zip
```

Upload paths:

- **Play Console:** Test and release > App bundle explorer > select the version > Downloads >
  Assets > upload arrow for the debug symbols.
- **Play Developer API:** `edits.deobfuscationfiles.upload` with `deobfuscationFileType = nativeCode`
  (`.../apks/{versionCode}/deobfuscationFiles/nativeCode`), in the same edit as the bundle upload.
  The `versionCode` is the bundle version code (`1131201` for `1.13.12-smart.1`). The service
  account setup is described above.
- **GitHub Action:** `r0adkll/upload-google-play` with `debugSymbols: <path to the zip>`.
- **fastlane supply:** pass the zip as `mapping` (`mapping_paths`); a `.zip` is uploaded as native
  symbols.

Symbols uploaded after a release only symbolicate crashes that happen afterwards.

## Upstream contributions

To send a feature or fix back to `GrakovNe/lissen-android`:

1. Branch from `upstream/main`.
2. Cherry-pick only fork commits that contain no fork-only packaging (`applicationId`, OAuth scheme, Play signing, ACRA, store listing).
3. Verify with `git range-diff upstream/main...HEAD`.
4. Open a PR from a fork branch against upstream; never push to upstream `main`.

Run `scripts/pr_check.sh` on the upstream-bound branch as well, and keep fork credentials and Play configuration out of the PR.
