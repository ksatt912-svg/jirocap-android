# JiroCap v1.0.3 Follow-Up Report — `antislop` Mode 2 (AFTER)

- **Date:** 2026-12-14
- **Resolved Findings:** All 12 items (`1` through `12`) from [audit-002-2026-12-14.md](audit-002-2026-12-14.md) + Live Log Box in Studio & Settings.

## Applied Fixes

1. **Finding 1 (Settings Light/Dark semantic contrast):** `Theme.kt` adds `JiroColors.successText/successContainer/warningText/warningContainer/errorContainer` using `#047857`/`#D1FAE5` and `#92400E`/`#FEF3C7` in Light mode (`>= 4.8:1`) and `#34D399`/`#FBBF24` in Dark mode (`>= 5.5:1`), wired via `LocalJiroDarkTheme` in `SettingsScreen.kt`.
2. **Finding 2 (44dp Delogo handles):** `InteractivePreviewStage.kt` sets `handleTouchPx` and Delete/Resize handle hit boxes to `44.dp`.
3. **Finding 3 (Dark error text contrast):** `Theme.kt` updates `DarkColors.error` to `#F87171` (`5.49:1` on `#1A2540`, `6.25:1` on `#121A2F`).
4. **Finding 4 (Hero card description contrast):** `HomeScreen.kt` uses full `onPrimaryContainer` (`#FFFFFF` on `#2563EB` = `5.17:1` dark; `#1E3A8A` on `#DBEAFE` = `8.49:1` light).
5. **Finding 5 (Outline border 3:1 contrast):** `Theme.kt` sets `HairlineDark = #647B9E` (`4.01:1` on `#121A2F`) and `HairlineLight = #64748B` (`4.76:1` on `#FFFFFF`).
6. **Finding 6 (Video import loading state):** `MainViewModel.kt` exposes `importingVideoName` and `HomeScreen.kt` renders a `LinearProgressIndicator` import card while copying/probing large files.
7. **Finding 7 (Voices empty state & Nara download progress):** `MainViewModel.kt` tracks `naraDownloadState` (`activeVoiceKey`, `percent`, `message`, `error`) and `VoicesScreen.kt` adds an empty-state card, inline `LinearProgressIndicator` per downloading voice, and Retry/Dismiss error card.
8. **Finding 8 (Studio error card + Retry/Dismiss + Live Log Box):** `StudioScreen.kt` shows an explicit `Pipeline Error` header with `ErrorOutline` icon, **Retry** (`retryLastPipelineAction()`), and **Dismiss** (`dismissPipelineError()`), plus the new collapsible `DiagnosticsLogBox` right below it.
9. **Finding 9 (System bars synced with theme):** `MainActivity.kt` updates `statusBarColor`, `navigationBarColor`, `isAppearanceLightStatusBars`, and `isAppearanceLightNavigationBars` on `settings.darkTheme` changes.
10. **Finding 10 (Delete confirmation dialog):** `HomeScreen.kt` opens an `AlertDialog` confirmation before deleting any project.
11. **Finding 11 (Custom Myanmar typography):** `Theme.kt` loads `MyanmarSansPro-Regular.ttf` and `Padauk-Bold.ttf` from assets into a custom `Typography` scale (with `FontFamily.SansSerif` fallback).
12. **Finding 12 (Key visibility toggle & Log Box Copy/Clear):** `SettingsScreen.kt` adds `44.dp` Show/Hide toggles (`PasswordVisualTransformation`) for Gemini and provider API key fields, and both `StudioScreen.kt` and `SettingsScreen.kt` embed `DiagnosticsLogBox` (color-coded `ERR`/`WARN`/`OK`, scrollable, auto-scroll, Copy All, Clear).
13. **Nara display name cleanup (Audit item 11):** Removed duplicate `♀` / `♂` Unicode glyphs from `NaraTtsClient.VOICE_CATALOG` and synced existing Room `voice_profiles` rows on startup in `JiroCapApp.kt`.
