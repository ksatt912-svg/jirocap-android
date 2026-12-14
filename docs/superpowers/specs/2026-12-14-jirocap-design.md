# JiroCap — Design Document

**Date:** 2026-12-14  
**App Name:** JiroCap (`com.jirocap.app`)  
**Target Repository:** `https://github.com/ksatt912-svg/jirocap-android.git`  
**Platform:** Android (Kotlin + Jetpack Compose + Media3 Hardware Transformer + OpenGL ES `GlEffect`)

---

## 1. Intent & Why

Create a clean, focused, standalone Android APK (**JiroCap**) rebuilt from scratch around the three proven **Studio 99** production workflows (**Recap Translate**, **Dubbing**, and **Original Recap** — including Studio 99's **Fair Use `1.5s pieces (N%)`** mode), while upgrading the visual finishing suite that creators actually need for Myanmar social/YouTube/TikTok recap publishing:

- **True GPU Delogo** (real pixel edge-interpolation like FFmpeg `delogo`, plus true pixel Gaussian Blur and Mosaic — replacing legacy dark translucent bars)
- **Flexible Ratio Crop** (`Original`, `16:9`, `9:16`, `1:1`, `4:5`, Fit/Fill/Zoom/Pan & custom crop framing)
- **Frame / Border Studio** (clean solid/rounded borders, cinema frames, glass shader frames, and branded accents)
- **Title & Episode Banner Overlay** (Burmese/English titles, episode tags, drag-to-place positioning, clean typography)
- **Lean TTS Stack** (**EdgeTTS**, **Nara Offline**, **Gemini TTS**, **VoxCPM2** — **ElevenLabs completely removed**)

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
1. **Faithful Studio 99 Core Workflows:**
   - **Recap Translate:** Audio transcription (Whisper/Gemini) or hardcoded subtitle OCR (ML Kit Latin + CJK) → Burmese narration with Telling Styles, Custom Style Note + Reference Sample Cloner, 3 Pacing Budgets (`Condensed`, `To The Point`, `Medium Detail`), Narrator POV toggle → TTS → Video Render.
   - **Dubbing Studio:** Multi-speaker + Male/Female voice-timbre diarization (judging voice resonance/timbre, not pitch alone) → natural spoken Burmese dialogue fitted to source line duration → Cast Voice Mapping → Vocal Attenuation (center-channel cancel) + Auto-Ducking + Custom BGM mix.
   - **Original Recap (4-Stage Memory Pipeline):**
     - Stage 1: Multimodal clip analysis (sequential keyframes + optional audio/Whisper hints → chronological beats with `visual_note`, `spoken_summary`, `CHAR_###`, `importance 1–5`).
     - Stage 2: Cross-clip Casting Editor unifying `CHAR_###` into an editable `CHARACTER REGISTRY` (`CAST SO FAR`).
     - Stage 3: Beat importance (`1–5`) & Recap Amount filtering (`Condensed`, `To The Point`, `Medium Detail`, `Full Story`).
     - Stage 4: Final Burmese storytelling narration with `WRITTEN CONTINUITY LEDGER` (`recap`, `end_state`, `new_facts`, `open_threads` + `TAIL OF PREVIOUS WRITTEN SECTION`) and Smart Cache (re-styling re-runs Stage 4 without re-analyzing video frames).
2. **Fair Use Mode (`1.5s pieces (N%)` + Auto Freeze):**
   - Available in both **Original Recap** and **Recap Translate**.
   - Configurable piece duration (default `1.5s`, range `1.0s–3.0s`), source keep percentage `N%` (`25%–100%`), optional **Auto Freeze (Default OFF)** inserting cloned-frame subtle Ken Burns `FREEZE_ZOOM` segments (`1.00 → 1.06`), and optional **Mirror (Flip Horizontal)**.
   - Deterministic timeline planner synced 1:1 with the narration track so audio never drifts out of sync.
3. **Pro Visual Finishing Suite (GPU Hardware-Accelerated):**
   - **True GPU Delogo (`DelogoGlEffect`):** Multi-box (up to 4 draggable/resizable boxes on live preview) with selectable per-box/global mode: **Delogo (4-edge bilinear pixel interpolation)**, **True Gaussian Blur**, **Mosaic Pixelate**, or optional **Dark Bar**.
   - **Ratio Crop:** Output aspect ratios (`Original`, `16:9`, `9:16`, `1:1`, `4:5`), Fit (blurred/colored backdrop) vs Fill (crop), plus manual Zoom & Pan / 4-edge crop handles.
   - **Frame / Border:** No Border, Solid/Rounded Custom Border (color, thickness, radius), Living/Frosted/Obsidian Glass shaders, Cinema Clean, Gold Stripe, JiroCap Electric Blue, Crimson Thriller, Emerald Studio.
   - **Title Overlay:** Video Title + optional Episode/Part badge (`EP 01`, `Part 1`), Myanmar fonts (`Padauk-Bold`, `MyanmarSansPro-Regular`), color, stroke, shadow, pill background opacity, font size, quick positions (Top / Upper-Third / Bottom) + drag-to-place.
4. **Custom Branding:** Use attached `jirocap_logo.png` for launcher icons (adaptive + legacy mipmaps) and in-app brand identity (Midnight Navy `#0A1020`, Electric Blue `#2563EB` / `#38BDF8`, Warm Gold `#F59E0B`).
5. **Clean TTS Stack:** EdgeTTS, Nara Offline (ONNX + Myanmar G2P), Gemini TTS, and VoxCPM2 only. Zero ElevenLabs code, UI, or settings.

### Non-Goals
- No ElevenLabs integration.
- No AI Story Image / Dhamma background / Bilibili downloader / Thumbnail Maker bloat from unrelated Studio99 modules.
- No FFmpeg-kit binary bundling (kept hardware-accelerated via Media3 + GLSL).
- No Google Play Store distribution (distributed as signed GitHub Releases APK).

### Anti-Goals (What Would Make This a Failure)
- Fake "blur" that just draws a solid/translucent dark rectangle instead of real GPU pixel interpolation/blur for Delogo.
- Audio/video desync when Fair Use `1.5s pieces` or `Auto Freeze` is enabled.
- Background render/transcription dying on HyperOS (Redmi K80 Pro) — must run inside a proper Android Foreground Service with wake lock and progress notification.
- Broken Myanmar font shaping/rendering in burned subtitles or Title banners.

---

## 3. Constraints

- **Target Device & OS:** Android `minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`, ABIs `arm64-v8a` and `armeabi-v7a` (primary test device: Redmi K80 Pro, HyperOS, `arm64-v8a`).
- **Build Environment:** Local device does not have JDK/Gradle installed; project builds, unit tests, and signed Release APKs run via **GitHub Actions** (`ubuntu-latest`, JDK 17, Gradle 8.11.1, Android SDK 35) on `ksatt912-svg/jirocap-android`.
- **Signing:** Persistent PKCS12 keystore via GitHub Actions repository secrets (`SIGNING_KEYSTORE_B64`, `SIGNING_KEYSTORE_PASS`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASS`), with safe unsigned/debug fallback if secrets are not yet configured.
- **Dependencies:** Proven Maven dependencies — Jetpack Compose BOM `2024.12.01`, Room `2.6.1` (KSP), Media3 `1.5.1` (ExoPlayer/Transformer/Effect), OkHttp `4.12.0`, Gson `2.11.0`, ONNX Runtime `1.22.0`, ML Kit Text Recognition `16.0.1` (Latin, Chinese, Japanese, Korean).

---

## 4. Approaches Considered

| Approach | Description | Trade-offs | Decision |
| :--- | :--- | :--- | :--- |
| **Approach A (Chosen)** | Clean Native Kotlin + Media3 Transformer + Custom GPU GLSL Shaders (`DelogoGlEffect`, Crop/Zoom/Pan, Glass/Border Frames, Title & Subtitle Overlays) | Hardware GPU render is 3–5× faster with low heat on Snapdragon 8 Elite, lean ~50MB APK, reliable CI build. Requires careful custom GLSL shader engineering & unit-tested coordinate math. | **Selected by user** |
| **Approach B** | Bundle `ffmpeg-kit` and execute Studio 99 FFmpeg CLI filtergraphs (`delogo`, `crop`, `zoompan`, `tpad`) | Exact 1:1 FFmpeg filter syntax, but official `ffmpeg-kit` Maven repo is retired, adds +60–80MB APK bloat, and software CPU encoding is slow and hot on long videos. | Rejected |
| **Approach C** | Hybrid Media3 + FFmpeg binary | Doubles APK size and codebase complexity for no capability gain over Approach A. | Rejected |

---

## 5. System Architecture & Modules (`com.jirocap.app`)

### 5.1 Package Structure
- `com.jirocap.app.data.local` — Room v1 database (`JiroCapDatabase`), `ProjectEntity`, `SegmentEntity`, `RenderConfigEntity`, `DelogoBox` (JSON list up to 4 normalized rects with per-box `DelogoMode`), `TitleOverlayConfig`, `CropConfig`, `FairUseConfig`, `VoiceProfileEntity`.
- `com.jirocap.app.data.settings` — DataStore preferences (multi-key Gemini/DeepSeek/OpenRouter/Groq/VoxCPM settings, UI language `MY`/`EN`, theme `DARK`/`LIGHT`, default TTS engine).
- `com.jirocap.app.engine.ai` — `ApiKeyRotator`, `LlmPromptBuilder`, `LlmTranslationEngine`, `OriginalRecapEngine` (4-stage pipeline + Smart Cache), `DubbingStudioEngine` (multi-speaker & timbre diarization), `TranscriptionEngine` (audio Whisper/Gemini), `VideoOcrEngine` (ML Kit hardcoded subtitle OCR).
- `com.jirocap.app.engine.tts` — `TtsOrchestrator`, `EdgeTtsClient` (+ `EdgeTtsDrm`), `NaraTtsClient` (+ `NaraG2p` with bundled TSV assets), `GeminiTtsClient`, `VoxCpmClient` (zero ElevenLabs).
- `com.jirocap.app.engine.audio` — `AudioExtractor`, `AudioPcmDsp`, `VocalAttenuationDsp`, `NarrationTrackBuilder`, `SmartSyncPlanner`.
- `com.jirocap.app.engine.video` —
  - `FairUseTimelinePlanner` (`1.5s pieces (N%)` + optional `Auto Freeze-Zoom` + `Mirror`, deterministic sync with narration track)
  - `DelogoGlEffect` (Custom OpenGL ES 2.0/3.0 `GlEffect` supporting up to 4 boxes with `DELOGO` bilinear 4-edge pixel interpolation, `GAUSSIAN_BLUR` multi-tap blur, `MOSAIC` pixelation, and `DARK_BAR`)
  - `CropAndTransformGlEffect` (Aspect ratio crop `Original / 16:9 / 9:16 / 1:1 / 4:5`, Fit with blurred/solid canvas vs Fill, manual crop edges, zoom/pan, horizontal mirror, subtle color/grain)
  - `FrameShaderGlEffect` & `StyledFrameOverlay` (Solid/Rounded customizable border + Living/Frosted/Obsidian Glass + Cinema/Gold/Electric Blue/Crimson/Emerald presets)
  - `TitleBannerOverlay` (Title text + Episode badge, Myanmar font support, pill/stroke/shadow, normalized `(x, y)` drag placement)
  - `SubtitleBurnOverlay` (Myanmar-safe burned subtitles with outline/shadow/box)
  - `RenderEffectBuilder` & `RenderEngine` (Media3 Transformer orchestration + `Mp4LosslessMerger` + `GalleryExportHelper` + Foreground Service `RenderForegroundService`)
- `com.jirocap.app.ui` — Jetpack Compose UI with JiroCap Midnight Navy + Electric Blue + Warm Gold theme:
  - **Home Tab:** Branded JiroCap header, 3 flagship Workflow Cards (**Recap Translate**, **Dubbing Studio**, **Original Recap**), Recent Projects list with mode badge & one-tap resume.
  - **Studio Tab:** Mode-tailored Stepper (`1. Import` → `2. Analyze/Transcribe` → `3. Script/Cast` → `4. Voice` → `5. Visual & Render`) + Interactive Video Preview Stage where users directly drag/resize **Delogo Boxes**, **Title Banner**, **Subtitle Y**, and **Crop/Frame** live.
  - **Voices Tab:** EdgeTTS, Nara Offline, Gemini TTS, VoxCPM2 manager + sample preview & cache cleanup.
  - **Settings Tab:** API keys & rotation, Theme (Dark/Light), Language (MY/EN), Default Fair Use & Export settings, Storage cleaner & diagnostics log.

### 5.2 True GPU Delogo Shader Design (`DelogoGlEffect`)
To match FFmpeg's `delogo` filter smoothly on Android GPU without CPU roundtrips:
- Passes normalized box coordinates `(x0, y0, x1, y1)`, mode (`0=DELOGO`, `1=BLUR`, `2=MOSAIC`, `3=DARK_BAR`), strength, and feather radius as GLSL uniforms for up to 4 boxes.
- **Mode `DELOGO`:** For every fragment `(u, v)` inside `[x0, x1] × [y0, y1]`:
  - Computes normalized local coordinates `tx = (u - x0) / (x1 - x0)` and `ty = (v - y0) / (y1 - y0)`.
  - Samples outside-edge pixels just beyond the box perimeter (`left = (x0 - eps, v)`, `right = (x1 + eps, v)`, `top = (u, y0 - eps)`, `bottom = (u, y1 + eps)`) with 3-tap border averaging to avoid single-pixel streaks.
  - Combines horizontal and vertical linear interpolations weighted inversely by distance to each edge (`wx = 1/(dLeft*dRight)`, `wy = 1/(dTop*dBottom)` — identical principle to FFmpeg's `vf_delogo.c`), then blends smoothly into the surrounding frame across a soft feather margin.
- **Mode `GAUSSIAN_BLUR`:** 2D multi-tap Gaussian kernel sampling actual texture pixels inside the box scaled by user `strength`.
- **Mode `MOSAIC`:** Snaps `(u, v)` to quantized grid cells inside the box scaled by `strength`.

### 5.3 Visual Pipeline Ordering (Deterministic — Resolved)
To prevent un-removed logos from bleeding into `Fit` blurred backdrops or drifting during `Auto Freeze-Zoom` (`1.00 → 1.06`), **Delogo executes in source video space BEFORE Crop/Fit/Mirror/Freeze-Zoom**, while the interactive preview stage maps user-drawn boxes 1:1 via `DelogoCoordinateMath.previewToSource(...)` (inverse affine mapping of crop, zoom, pan, and mirror):
1. **Source Clip / Fair Use Timeline Selection** (`1.5s pieces (N%)` clip slicing + `FREEZE_ZOOM` still-frame intervals)
2. **Delogo Shader (`DelogoGlEffect`)** — operates in raw source texture coordinates (before backdrop blur, mirror, or freeze-zoom scaling)
3. **Crop, Ratio & Camera Transform (`CropAndTransformGlEffect`)** — aspect ratio (`Original / 16:9 / 9:16 / 1:1 / 4:5`), `Fit` (blurred/solid backdrop) vs `Fill` (crop), manual crop/zoom/pan, horizontal mirror, and `Auto Freeze-Zoom` (`1.00 → 1.06`)
4. **Frame / Border (`FrameShaderGlEffect` / `StyledFrameOverlay`)** — Solid/Rounded custom border, Living/Frosted/Obsidian Glass, Cinema, Gold Stripe, JiroCap Electric Blue, Crimson, Emerald
5. **Title Overlay & Subtitle Burn-In (`TitleBannerOverlay`, `SubtitleBurnOverlay`)** — rendered crisp at final output resolution on top of the frame

### 5.4 Fair Use `1.5s pieces (N%)`, Auto Freeze & Audio-Video Sync Rules *(Verified against Studio 99)*
- **Fair Use `1.5s pieces (N%)` (Recap Translate & Original Recap):**
  - Default `55%` (recommended cap `≤65%` with gentle UI warning above `65%` to avoid excessive freezing).
  - Slices source footage into `1.5s` (`1500ms`) pieces played cleanly (e.g., `0.5x` = `3.0s` output or mild bounded speed), skipping intermediate pieces according to `N%`.
- **Auto Freeze (Default OFF) & `freezedetect`:**
  - **When OFF (default):** Uses smooth bounded slow-motion (`1.0x–1.25x` / `0.5x` in Fair Use) without stopping frames.
  - **When ON:** Caps slow-motion at `1.35x` and inserts short `FREEZE_ZOOM` (`1.00 → 1.06`) holds **only on low-motion / still spots** detected by fast `320px`-wide frame-difference (`freezedetect`) scanning so characters don't freeze awkwardly mid-action.
- **Classic vs. Flow Synthesis (`v63-flow`):**
  - **Classic (`တစ်ကြောင်းချင်း`):** Synthesizes each line individually and aligns per segment/beat.
  - **Flow (`တစ်ဆက်တည်း Voice-Over`, EdgeTTS):** Groups consecutive lines into blocks, requests EdgeTTS with `wordBoundaryEnabled=true`, slices clean per-line spans from the continuous voice-over using word timings, and trims inter-line silences (`~1.0s → ~0.25s`, or `≥0.9s → 0.28s`).
- **Own Voice / Custom Audio + Smart Split:**
  - Supports paragraph-by-paragraph mic recording or importing MP3/WAV narration, then uses silence-based **Smart Split** to align video segments without altering the user's audio speed or pitch.
- **Dubbing Sync Rule:** Source video timeline is strictly locked `1:1`; longer Burmese dialogue lines reconcile via bounded TTS duration-fit (`≤1.25x` PCM time-stretch) + concise dialogue prompting.

### 5.5 Studio 99 Prompt, Script & Audio Fidelity Contracts *(Verified against Studio 99)*
- **Original Recap 4-Stage Verbatim Contracts:**
  - **Stage 1 (55s Windows, `480p @ 8fps` + `64kbps` mono AAC or keyframe+speech fallback):** Extracts chronological non-overlapping `dialogue` / `visual` / `mixed` beats (`source_dialogue`, `dialogue_meaning`, `visual_action`, `actors`, `targets`, `CHAR_###` / `NEW_#`, `identity_evidence`, `registry_updates`, `uncertainties`, `confidence`).
  - **Stage 2 (Casting Editor):** Unifies `CHAR_###` into `P001, P002...` with locked Burmese spelling `name_my`, `other_names`, `gender`, `look`, `role`, and `[clip, CHAR_ID, cast_id]` mapping.
  - **Stage 3 (Beat Scoring `1–5`):** Filters minor/filler beats while guaranteeing beats `3–5` preserve plot causality.
  - **Stage 4 (Final Burmese Storyteller + Self-Repair):** Injects `WRITTEN CONTINUITY LEDGER` (`recap`, `end_state`, `new_facts`, `open_threads`), `TAIL OF PREVIOUS WRITTEN SECTION`, `after_skipped` / `introduce` tags, 3 pacing budgets (`Condensed ~50%`, `To The Point`, `Medium Detail = 1.4x min 2.5s`) + `Full / Smart Sync`, Telling Styles (`Natural`, `Light & friendly`, `Gripping & tense`, `A little playful`, `Calm & clear`, `Custom Note + Sample`), Narrator POV (`3rd` / `1st` person), and targeted JSON repair for rejected beats.
- **Burmese Spoken Grammar & Dubbing Pronoun Rules:**
  - **Recap Grammar:** Conversational storyteller endings (`လိုက်တယ် / သွားတယ် / ခဲ့တယ် / နေတယ် / တော့တယ် / ပါတော့တယ်`), no repetitive `ပါတယ်`, no literary forms (`သည် / ၏ / ၌ / ၍ / ထို / ၎င်း / သို့သော် / ထို့နောက်`), no audience-address particles (`ခင်ဗျာ / ရှင် / နော်`), no meta camera narration (`ပြထားပါတယ် / မြင်ရပါတယ်`), and reported speech instead of quotation marks.
  - **Recap Translate Auditor:** Optional pre-pass `CONTEXT MEMORY` (`mm` name lock) + `STRICT SENTENCE-LOCKED TRANSLATION AUDITOR` ensuring every fact stays locked inside its exact source `ID`.
  - **Dubbing Pronouns:** Strict speaker-gender pronoun consistency (`ကျွန်တော်/ငါ/ခင်ဗျား/မင်း` vs `ကျွန်မ/ငါ/ရှင်/နင်`), never mixing male/female pronouns in a single line, matched to tone & relationship.
- **Smart Cache, Rotation & Fallback:**
  - Editing script lines, Telling Style, or Budget re-runs Stage 4 / TTS without re-analyzing video frames; tapping any script line previews that exact source video segment; leaving a line blank omits/hides it cleanly.
  - Up to 20 API keys rotated across providers; if EdgeTTS fails or returns HTTP `403`, auto-falls back to Gemini TTS.
  - Audio export normalized toward `-18 LUFS` (`loudnorm` equivalent gain/limiter in `AudioPcmDsp`), exported at `720p HD (1280p long edge)` or `1080p FHD (1920p long edge)` at `24 fps` (or source fps).

### 5.6 TTS Contracts, AI Provider Modality Matrix & Binary Assets *(Resolved)*
- **Nara Offline TTS:** Reuses proven `NaraTtsClient` + `NaraG2p` ONNX contract from local `studiomax-android`. Small G2P TSV files (`lexicon_exceptions.tsv`, `mined_rules.tsv`) are bundled in `app/src/main/assets/nara_g2p/`; the ~173 MB ONNX voice pack is auto-detected from local `.nara` storage or downloaded once on demand in the **Voices** tab (keeping the APK ~50 MB).
- **VoxCPM2:** Reuses proven Gradio 4/5 client contract from local `studiomax-android` (`VoxCpmClient` — user-configured Kaggle/Colab/Modal/Hugging Face Space URL + optional reference audio clip ≤10 MB + reference transcript + `PREVIEW`/`FINAL`/`MAX` timesteps).
- **Gemini TTS:** Targets Gemini `generateContent` API (`gemini-2.5-flash-preview-tts` / `gemini-2.5-pro-preview-tts`, `responseModalities: ["AUDIO"]`), reusing the configured Gemini API keys & rotator.
- **EdgeTTS:** Reuses proven `EdgeTtsClient` + `EdgeTtsDrm` WebSocket client (`my-MM-NilarNeural`, `my-MM-ThihaNeural`) with `wordBoundaryEnabled` support for **Flow** mode.
- **ElevenLabs:** Completely excluded (zero client code, settings, or UI).
- **AI Provider-to-Modality Mapping:**
  - **Gemini (multi-key rotator):** Required for Original Recap Stage 1 (55s `480p @ 8fps` clips or keyframes+speech hints), Dubbing audio-timbre diarization, and Gemini TTS; also supports text translation and Stages 2–4.
  - **Groq / OpenAI-compatible / Local Whisper (`ggml-small-q5_1.bin`):** Fast audio speech transcription.
  - **ML Kit (on-device):** Hardcoded video subtitle OCR (Latin, Chinese, Japanese, Korean).
  - **DeepSeek / OpenRouter:** Text translation, Dubbing text-inference fallback, and Original Recap Stages 2–4.
- **Project Scope & Max Runtime:** Single source video per project, internally chunked into sequential 55s analysis windows for Original Recap Stages 1–2. Supports up to **2-hour movies** via disk-streamed PCM DSP (`AudioPcmDsp`, `VocalAttenuationDsp`, `NarrationTrackBuilder`) and segmented export via `Mp4LosslessMerger`.
- **Verified Local Binary Assets to Copy into `jirocap-android`:**
  - Launcher/Brand Logo: `/data/user/0/id.vern.antigravity/files/.gemini/antigravity-app/brain/39ab7719-1d11-45e2-b565-3117eafb4715/.user_uploaded/jirocap_logo.png`
  - Myanmar Fonts: `Padauk-Bold.ttf`, `MyanmarSansPro-Regular.ttf` (from `projects/studiomax-android/app/src/main/assets/fonts/`) + custom `.ttf`/`.otf` font picker at runtime
  - Nara G2P Tables: `lexicon_exceptions.tsv`, `mined_rules.tsv` (from `projects/studiomax-android/app/src/main/assets/nara_g2p/`)
  - Studio 99 Reference Strings: `brain/c9cad0fb-29d2-4d6d-8cd3-47db24ae967a/scratch/studio99/libapp_strings.txt`

---

## 6. What's Left to the Builder

- Exact Room table column definitions & TypeConverters (single clean `version = 1` schema).
- Exact GLSL uniform packing and Media3 `BaseGlShaderProgram` lifecycle management + fallback if GPU caps vary.
- Interactive Compose drag/resize handle gestures for Delogo boxes, Crop frame, and Title banner.
- Unit tests for: `FairUseTimelinePlanner`, `DelogoCoordinateMath`, `CropMatrixMath`, `OriginalRecapEngine` (prompt/JSON/ledger continuity), `DubbingStudioEngine` (diarization/voice mapping), `LlmPromptBuilder` (telling styles/budgets), `TtsOrchestrator` (verifying 4 engines & zero ElevenLabs).
- Creating GitHub repo `ksatt912-svg/jirocap-android`, configuring `.github/workflows/build-apk.yml` & `unit-tests.yml`, generating adaptive launcher icons from `jirocap_logo.png`, and building the first Release APK (`v1.0.0`).
