# Miro Android — Development Status

- **Repository**: `https://github.com/SteveCorner65/Miro-Android`
- **Original `main` commit (recovery point)**: `c41954a` (`backup/pre-recovery-c41954a`)
- **Integrated translation baseline**: `feature/local-manga-translation` (`d007929dd47de518a0ad2643e609c27ebe2fd305`, 87 commits ahead of `c41954a`)
- **Current working branch**: `dev/miro-completion`
- **Version**: `0.1.7` (`versionCode = 17`, `applicationId = com.kotatsu.deepsync`, preview `.preview`, `minSdk = 26`, `targetSdk = 37`)
- **Last updated**: 2026-12-24

## Milestones

- [x] **M1 — Recovery point & baseline verification** (`backup/pre-recovery-c41954a`, baseline `feature/local-manga-translation` at `d007929`)
- [x] **M2 — Recovery package integration** (all 16 Kotlin snapshots reviewed/merged carefully, `ReaderSettingsFragment.kt` partial edit completed, `values/` English preserved intact, `values-ar/` secondary XMLs placed properly)
- [x] **M3 — Translation system & reader bug fixes** (implemented, compiled, unit tested)
- [x] **M4 — Miro branding fixes & monochrome launcher icon** (`MainActivity` Getsu tint guard, vector `ic_launcher_monochrome.xml`, Miro about copy)
- [x] **M5 — Full Arabic localization & RTL support** (merged 810 entries from `part1.py`+`part2.py`, 4 secondary XMLs in `values-ar/`, 17+ Arabic plurals with `minutes` `other` typo fixed, 0 missing translatable strings/plurals/arrays, `dir="rtl"`/`lang="ar"` for EPUB Arabic translations)
- [x] **M6 — Reader & stability regression coverage** (3 new unit test suites: `TextShieldTest`, `NovelTranslatorUtilsTest`, `MangaTranslationTextTest`)
- [x] **M7 — GitHub Actions workflow fixes** (`android-preview.yml` triggers on `main` & `dev/miro-completion`, `android-translation-check.yml` triggers on `main` & `dev/miro-completion`, `jekyll-gh-pages.yml` manual-only, renamed `apply-patch .yml` → `apply-patch.yml`)
- [ ] **M8 — Preview APK build, validation & GitHub publishing** (in progress)

## Changes Applied in Recovery Integration

1. **`BitmapDecoderCompat.kt`**: `ImageDecoder.ALLOCATOR_SOFTWARE` on API 28+ (prevents `HARDWARE` bitmap `getPixel()` crashes in `MangaPageRenderer`) + bounded byte reader (`maxBytes`).
2. **`PageLoader.kt`**: passes `MangaTranslationLimits.MAX_COMPRESSED_IMAGE_BYTES` into `decodeScaled` for ZIP, file, and URI sources (closes `-1` size bypass).
3. **`DoubleReaderFragment.kt`**: guards `position < 0` in `isCurrentPageTranslated`, `restoreOriginalPage`, and `getCurrentState`; falls back to `findFirstVisibleItemPosition()`.
4. **`LocalMangaTranslationEngine.kt` & `ReaderSettingsFragment.kt`**: added `TranslationModelState` `StateFlow`, `refreshModelStatus()`, `deleteTranslationModel()`, download cancel/retry, explicit error details, confirmation dialog, and safe `TextShield.restoreOrNull()` fallback in `translatePage()`. Completed the partial `ReaderSettingsFragment.kt` recovery snapshot (`collectAsState`, `modelJob`, `showDeleteModelDialog`).
5. **`MangaPageRenderer.kt`**: hardware bitmap safety copy with `recycle()` in `finally`, edge-safe background ring sampling, `normalizeOcrText()` / `normalizeDisplayText()`, improved Arabic RTL layout (`FIRSTSTRONG_RTL`, `LINE_SPACING_MULT = 1.05f`, `MAX_LINES = 8`, `MAX_BACKGROUND_DEVIATION = 28.0`).
6. **`NovelTranslator.kt`**: fixed `document.selectFirst("html")` (was invalid `documentElement()`), sets `lang` and `dir="rtl"` for RTL targets (`ar`, `he`, `fa`, `ur`), HTTP 429/503 `Retry-After` backoff (`RetryableTranslateException`), extracted `parseTranslateResponse()` and `isRtlLanguage()`.
7. **`ReaderActivity.kt`**: added Settings action on model-required snackbar and `TranslationOperationTimeoutException` message handling.
8. **`EpubReaderFragment.kt`, `NovelReaderChrome.kt`, `TranslationDialogs.kt`, `AdvancedNovelSettingsFragment.kt`, `NovelReaderSettingsFragment.kt`, `StyleChooser.kt`**: replaced hardcoded English strings with resource strings; removed dead `KEY_NOVEL_TRANSLATE_ENGINE` and `KEY_NOVEL_TRANSLATE_AUTO_DL` controls; fixed non-composable `context.getString(...)` in `AdvancedNovelSettingsFragment.kt`.
9. **`MainActivity.kt` & `ic_launcher_monochrome.xml`**: restored Getsu icon tint while keeping Miro logo untinted; replaced opaque bitmap monochrome icon with clean vector `M` monogram in adaptive safe zone.
10. **Arabic resources (`values-ar/`)**:
    - Merged all 810 dictionary entries from recovery `part1.py` (420) and `part2.py` (390) into `values-ar/strings.xml` (total 1,979 entries, 0 duplicates, 0 format mismatches, 0 double-escapes).
    - Placed Arabic `cloudstream_strings.xml` (40), `strings_mode_fan.xml` (3), `strings_packs.xml` (50), and `strings_widget.xml` (32) into `values-ar/` while preserving English files in `values/`.
    - Updated `values-ar/plurals.xml` and fixed `minutes` `quantity="other"` typo (`%1$d ساعة` → `%1$d دقيقة`).
    - Verified: 0 missing translatable strings, 0 missing plurals, 0 missing string-arrays across `values/` vs `values-ar/` (2,128 unique Arabic resources).
11. **GitHub Actions**: fixed `android-preview.yml`, `android-translation-check.yml`, `jekyll-gh-pages.yml`, renamed `apply-patch .yml` → `apply-patch.yml`.

## Tests & Verification Status

Distinction per verification level:

- **XML / Resource validation**: PASSED (`aapt2` / `mergeDebugResources` / `mergePreviewResources` / `processDebugResources` + Python XML/placeholder/duplicate checks).
- **Compilation**: PASSED (`:app:compileDebugKotlin`, `:app:compilePreviewKotlin`, `:app:compileDebugJavaWithJavac`, `:app:compilePreviewJavaWithJavac`, `:app:compileDebugUnitTestKotlin`, Hilt).
- **Unit tests**: PASSED — `./gradlew :app:testDebugUnitTest --no-daemon --max-workers=2 --stacktrace` → **BUILD SUCCESSFUL** (**74 suites, 344 tests, 0 failures, 0 errors, 0 skipped**).
  - Includes new suites: `TextShieldTest` (5), `NovelTranslatorUtilsTest` (1), `MangaTranslationTextTest` (3).
- **Integration / Emulator / Physical Android device tests**: **Not executed** in this headless Linux environment (no physical device / emulator tested).

## Remaining Known Follow-ups (P1/P2)

- A few remaining hardcoded labels in `StyleChooser.kt` (`Font`, `Dock icons`, `List animation`, `Replace`/`Import`/`Remove`).
- Optional `KEYSTORE_BASE64` GitHub Actions secret is not configured in the repository (preview APKs fall back to debug signing key).
- On-device verification of ML Kit Arabic model download, OCR lettering visual quality on complex manga bubbles, RTL EPUB reading, anime playback, and offline downloads.
