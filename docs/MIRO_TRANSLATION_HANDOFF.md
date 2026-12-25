# Miro Translation Overhaul — Technical Handoff

Branch: `feature/miro-translation-overhaul`  
Base commit: `d10bdfb` (`feature/miro-translation-quality`, draft PR #2)  
Application IDs preserved: `com.stevecorner65.miro` (stable), `com.stevecorner65.miro.preview` (preview), version `0.1.8` (`versionCode 18`).  
Licensing preserved: GPL-3.0 upstream notices + SIL OFL-1.1 attribution in `docs/licenses/TAJAWAL-OFL.txt`.

Draft PR #1 (`rebuild/miro-yugen-0.1.8`) and Draft PR #2 (`feature/miro-translation-quality`) were **not merged** and `main` was **not modified**.

## 1. Original Problems & Root Causes

1. **AI timeouts & permanent band lockout**
   - `ReaderVision.kt` used a 28s call timeout, `retryOnConnectionFailure(false)`, and no `thinkingConfig` for Gemini 3.x models (default thinking consumes extra latency/tokens and pushes panel calls past 28s).
   - `ReaderVision.kt` uploaded full-resolution band images (up to 2000px wide, JPEG quality 88) without separating static `systemInstruction` for Gemini prefix caching.
   - `PageAssistance.kt` set `retryAfter[band] = Long.MAX_VALUE` on any single failure, permanently blocking that band until Translate was restarted, and only saved non-AI results to disk cache.
   - `PageAssistance.kt` ran up to 3 concurrent Vision calls (`Semaphore(3)`), triggering 429/503 contention on mobile/free-tier keys.
   - `PageAssistance.kt` read-aloud Vision call used an aggressive `4500L` timeout.
   - `PageLens.kt` used default OkHttpClient without explicit call/read timeouts.
2. **Solid white/colored sticker rectangles erasing borders & artwork**
   - `PageAssistance.kt` sampled 36 inset border pixels (`surround()`) and drew an opaque `Canvas.drawRoundRect(area, ...)` over the entire bounding box, slicing through curved balloon borders and placing flat stickers over SFX/artwork.
3. **Arabic typesetting & RTL defects**
   - `Letters.typeset()` did not set `TextDirectionHeuristics.RTL` (causing bidi punctuation flips), used harsh `Typeface.DEFAULT_BOLD`, wrapped inside rigid rectangles instead of balloon interiors, and styled SFX inside opaque boxes.
4. **Literal / mixed-language translation & glossary placeholder bugs**
   - `PageAssistance.kt` used `MIROTERMZXQ${index}QXZ` with plain `.replace(...)`, which silently broke whenever Google Translate inserted spaces or changed casing.
   - No `SfxDictionary`, no `TranslationValidator`, no rolling cross-band/cross-page context memory, and no targeted repair pass for untranslated English or mixed Arabic/English leftovers.

## 2. Implemented Architecture

New modular package: `android/app/src/main/kotlin/org/koitharu/kotatsu/reader/ui/translation/`

- **`ComicTranslationModels.kt`**: Shared pure-Kotlin models (`TextKind`, `InpaintMode`, `BalloonShape`, `PixelBox`, `DetectedBlock`, `ValidationIssue`, `CleanedPatch`).
- **`ComicInpainter.kt`**: Pure-Kotlin pixel-level text cleaner & background reconstruction engine (zero native `.so` or ML model bloat):
  - Edge-aware interior flood fill for enclosed `SPEECH`/`THOUGHT` balloons (preserves exact curved borders, leaves `alpha = 0` outside, extracts `BalloonShape` chords for oval wrapping).
  - Interior grid + inset border sampling for balloons/narration boxes (never polluted by black outlines or outer sky); outer ring sampling for tight `SFX`/`SIGN` boxes.
  - 2px interior erosion on gradient balloons to avoid dark border anti-aliasing smudges.
  - Per-pixel glyph stroke masking with connected-component filtering (drops 1px noise and preserves thin horizontal/vertical speedlines and panel borders).
  - Distance-ordered Telea-inspired boundary propagation + iterative Gauss-Seidel harmonic (Laplace) diffusion strictly inside masked pixels.
  - Honest fallback to `InpaintMode.TRANSLUCENT_BACKDROP` when background variance/mask coverage is too chaotic to erase safely.
- **`ArabicTextRules.kt`**:
  - Smart Arabic punctuation normalization (`?`→`؟`, `,`→`،`, `;`→`؛` skipping decimals/Latin prose) without breaking HarfBuzz shaping.
  - `SfxDictionary` mapping common English manhwa/manga SFX (exact, elongated like `BOOOOM!`, repeated like `BAM BAM!`) to natural Arabic equivalents.
  - `GlossaryProtector`: case-insensitive, whole-word, whitespace/hyphen/case-tolerant placeholder restoration (`QZ\d+ZQ`).
  - `TranslationValidator`: flags empty, leaked placeholder, untranslated source, mixed Arabic/English, and duplicate outputs while allowing glossary terms and gaming abbreviations (`HP`, `MP`, `Lv`, `S`–`SSS`, etc.).
  - `RegionClassifier`: heuristic classification for on-device OCR blocks.
- **`TranslationContextMemory.kt`**: Thread-safe rolling chapter dialogue memory passed into AI Vision prompts for pronoun/tone/name consistency across bands and pages.
- **`ComicTypesetter.kt`**:
  - Bundled **Tajawal** OFL-1.1 Arabic fonts (`miro_arabic_medium.ttf`, `miro_arabic_bold.ttf`, `miro_arabic_extrabold.ttf`, ~179 KB total).
  - Explicit `TextDirectionHeuristics.RTL`, `BREAK_STRATEGY_BALANCED`, `BalloonShape` chord fitting, binary-search font sizing.
  - Distinct SFX/SIGN styling: bold/extrabold display font, contrasting outer stroke halo, rotation support (`angle`), and NO opaque rectangle when inpainted.
  - Compact high-opacity pill only on `TRANSLUCENT_BACKDROP` fallback so Arabic never overlaps untranslated source lettering illegibly.
- **`StandardTranslator.kt`**: Isolated Google Translate fallback provider (`clients5.google.com/translate_a/t?client=dict-chrome-ex`) with explicit timeouts, exponential backoff retries on `429`/`5xx`, `SfxDictionary`, `GlossaryProtector`, and targeted untranslated retry.
- **`ReaderVision.kt`**:
  - Tuned OkHttpClient (`connect=10s`, `write=15s`, `read=45s`, `call=50s`, `retryOnConnectionFailure=true`).
  - Gemini 3 `thinkingConfig: { thinkingLevel: "low" }` with automatic HTTP 400 fallback cached per model ID.
  - Static `systemInstruction` separation for Gemini implicit prefix caching.
  - Image upload capped at `1280px` max edge (JPEG 82).
  - Structured JSON `{box, kind, original, text, angle}` with backward-compatible parsing for legacy `{box, text}`, markdown fences, bare arrays, and OpenAI content-part arrays.
  - Bounded exponential backoff retries respecting `Retry-After`.
  - Fast text-only `repairTranslations(...)` pass for validator-flagged blocks.
  - Verified Gemini model picker (`gemini-3.1-flash-lite`, `gemini-3.5-flash-lite`, `gemini-3.6-flash`, `gemini-3.8-flash`) + **Test connection** button in `VisionSettings`.
- **`PageAssistance.kt`**:
  - Replaces `Long.MAX_VALUE` lockout with bounded exponential backoff (`2.5s → 6s → 14s`, max 3 auto retries) + in-reader **`Retry failed panels`** button (`retryFailed()`).
  - Disk cache (`miro-vision-v7`) now covers **both AI Vision and Standard** results (versioned by provider/model ID, glossary signature, layout, source/target — never stores API keys).
  - Byte-bounded 24 MB `LruCache<String, Bitmap>` for alpha-masked cleaned patch bitmaps.
  - Limits AI Vision concurrency to `Semaphore(2)` (`1` preload); read-aloud Vision timeout raised to `9000L`.
- **`PageLens.kt`**: Added explicit OkHttp timeouts (`connect=6s`, `read=10s`, `write=8s`, `call=12s`).

## 3. Build & Verification Results

- **Unit tests (`./gradlew :app:testDebugUnitTest`)**: **370 tests passed, 0 failed, 0 errors, 0 skipped** (includes 17 new translation/inpainting/parser/context tests and `testImplementation 'org.json:json:20240303'`, test-only).
- **Preview APK (`./gradlew :app:assemblePreview`)**: **BUILD SUCCESSFUL**
  - Output: `android/app/build/outputs/apk/preview/app-preview.apk` (`86 MB`, `applicationId: com.stevecorner65.miro.preview`, `versionName: 0.1.8`, `versionCode: 18`)
  - SHA-256: `b4071f1c650331d10df2b312b1d6e00bc0c33f9cb8f9b1fb90a1935a35d8ecaa`
  - Verified `res/font/miro_arabic_{medium,bold,extrabold}.ttf` are packaged in the APK.
- **Visual inspection (JVM synthetic page)**: Inspected `inpaint_before_after_v3.png` generated by `VisualComparisonGenerator` comparing Original | Legacy solid-rectangle patches | New `ComicInpainter` + Tajawal RTL Arabic.
  - Per-region JVM timings: `white_oval_long` 19.0ms (`balloon`, `shape=true`), `dark_balloon` 14.6ms (`balloon`, `shape=true`), `narration_box` 6.9ms (`rect_box`), `sfx_outlined_dark_bg` 16.1ms (`harmonic_glyphs`), `sfx_over_gradient` 14.4ms (`harmonic_glyphs`), `sfx_complex_bg` 3.9ms (`translucent_backdrop`).

## 4. Known Limitations & Items Requiring Real-Device Verification

- **No real Android device/emulator test was executed** in this headless Linux environment; Android `StaticLayout` + HarfBuzz rendering, `SubsamplingScaleImageView` zoom alignment, touch scrolling smoothness, and memory pressure on real manga/manhwa chapters still need device verification.
- **No live paid/personal AI API call was executed** (no user API key is stored in the environment). Test connection + end-to-end Gemini/OpenAI response quality must be verified with the user's own API key in Settings → AI text recognition.
- **Visual test used synthetic comic panels**, not copyrighted real manga/manhwa scans. Complex halftone screentones, dense hair/cross-hatching behind SFX, and curved/vertical SFX still benefit from real-chapter spot checks.
- **Known minor visual trade-offs**:
  - `white_oval_short` and `gradient_balloon` fell back to `harmonic_glyphs` instead of `balloon` on the synthetic sheet (visually clean interiors, though `gradient_balloon` showed very faint inner-edge softness near the maroon stroke).
  - `sfx_over_gradient` (`BOOM!`) slightly blurs thin horizontal white speedlines directly under the thick black strokes (inherent limitation of lightweight non-ML harmonic diffusion).
  - `sfx_complex_bg` (`WHOOSH!`) keeps the chaotic background intact and places `ووش!` inside a compact dark pill; the pill width should tightly cover long wide source SFX on real scans.
- **Standard fallback (`clients5.google.com`)** remains an unofficial free endpoint with no SLA and literal translation quality; users should configure a Gemini API key (Google AI Studio offers a limited free tier subject to Google's quotas) for high-quality contextual Arabic.

## 5. External Credentials Required (Optional)

- For **AI contextual translation**: add your own **Gemini API key** (from Google AI Studio) or **OpenAI-compatible HTTPS `/v1` base URL + key** inside the app under **Settings → AI text recognition** (stored locally via `SecretStore`; never hardcoded in source).
- For **Standard fallback**: no API key required.

## 6. Prioritized Next Steps

1. Install and smoke-test the preview build on a real Android device against 2–3 real English manhwa/manga chapters (test both AI mode with your key and Standard fallback).
2. Tune `ComicInpainter` thresholds if real screentones/colored manhwa bubbles show residual halos or miss enclosed flood fill.
3. Consider adding an optional in-app "Clear translation cache" action inside the reader Translate sheet if users frequently iterate on prompts/models.
4. Keep Draft PR #1 and PR #2 as drafts until real-device smoke tests confirm visual quality and stability.
