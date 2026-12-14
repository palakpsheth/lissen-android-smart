# Release & Google Play Publishing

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
  account setup is described below.
- **GitHub Action:** `r0adkll/upload-google-play` with `debugSymbols: <path to the zip>`.
- **fastlane supply:** pass the zip as `mapping` (`mapping_paths`); a `.zip` is uploaded as native
  symbols.

Symbols uploaded after a release only symbolicate crashes that happen afterwards.
