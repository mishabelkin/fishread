# Read!

`Read!` is an Android reading app that runs entirely on the phone. It opens PDFs and web
articles, converts them into a clean reader view, and can read the text aloud with
synchronized sentence highlighting and background playback.

See [APP_SUMMARY.md](APP_SUMMARY.md) for a full feature and screen walkthrough, and
[TODO.md](TODO.md) for the current roadmap.

## Features

- **Open documents**: paste a PDF or article URL, pick a local PDF, or share/open links
  from other apps; the last opened document is restored on launch
- **Clean reading view**: on-device text extraction with headings and paragraphs,
  header/footer and footnote separation for PDFs, chrome/noise stripping for web pages
- **Read aloud**: tap a sentence to start, active sentence highlighting with auto-follow,
  speed controls, and lock-screen/Bluetooth controls via a foreground playback service
- **Reading state**: history, bookmarks, a `To read` list, per-document reading progress,
  and cached extracted documents — all stored locally
- **Browser capture fallback**: an optional accessibility service can capture article text
  directly from a browser when normal extraction fails
- **On-device cleanup (experimental)**: optional local LLM cleanup of extracted text via
  MediaPipe / LiteRT

## Build and run

1. Open the project folder in Android Studio and let Gradle sync.
2. Build and run the `app` module on a device or emulator (min SDK 26, target SDK 36).

Or from the command line:

```
gradlew.bat assembleDebug        # build
gradlew.bat testDebugUnitTest    # run unit tests
```

The automated suite uses local fixtures, including generated PDFs and tiny model files.
The desktop extraction verifier shares the Gradle test runner but is skipped unless
given an input. To run it explicitly against a saved article:

```powershell
.\tools\run_extraction_verifier.ps1 -HtmlFile .\article.html -NoOpen
```

JVM and Robolectric tests do not verify a physical phone's speech engine,
System UI shortcut, or native model inference.

## Toolchain

- Gradle wrapper `8.13`
- Android Gradle Plugin `8.13.2`
- Kotlin `2.3.10`
- Jetpack Compose (BOM `2026.02.01`), Material 3
- Java 17

## Key dependencies

- `com.tom-roush:pdfbox-android` and `com.artifex.mupdf:fitz` — dual-engine PDF text extraction
- `org.jsoup:jsoup` — web article extraction
- `androidx.media3` (ExoPlayer + session) — media session / lock-screen playback controls
- `com.google.mediapipe:tasks-genai`, `com.google.ai.edge.litertlm` — optional on-device
  LLM text cleanup
- JUnit 4 + Robolectric for unit tests

## Project layout

- `app/src/main/java/org/read/mobile/MainActivity.kt` — Compose UI, screens, reader interactions
- `app/src/main/java/org/read/mobile/PdfReaderViewModel.kt` — document opening, caching, persistence
- `app/src/main/java/org/read/mobile/ReaderDocumentLoader.kt` — PDF/web extraction pipeline
- `app/src/main/java/org/read/mobile/ReaderPlayback*.kt` — speech segmentation and the
  foreground playback service
- `app/src/main/java/org/read/mobile/ReadAccessibilityService.kt` — browser text capture
- `app/src/test/java/org/read/mobile/` — unit tests for extraction heuristics, playback,
  and storage
