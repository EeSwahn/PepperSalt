# Project Memory: NcmConverter (Android)

## 1. Project Overview

Android tool to convert NCM (NetEase Cloud Music) files to standard FLAC/MP3 formats.

- **Path**: `d:\music`
- **Language**: Kotlin, Jetpack Compose
- **Key Features**: Decryption (AES/RC4), Metadata Tagging (Jaudiotagger), Cloud Lyrics/Cover Fetching, Vocal Separation (MDX-Net).

## 2. Technical Stack

- **OS**: Android (MinSdk 26, TargetSdk 36)
- **UI**: Jetpack Compose (Material3)
- **Networking**: OkHttp (No Retrofit)
- **AI/ML**: ONNX Runtime Android (`1.19.0` for 16KB page support), JTransforms (FFT)
- **Build**: Gradle KTS, Version Catalogs (`libs.versions.toml`)

## 3. Current Status & Critical Issues (PLEASE READ)

**User is reporting persistent crashes during "Generate Accompaniment" (Vocal Separation).**

### The Problem: OOM (OutOfMemoryError)

The `VocalSeparator.kt` feature extracts instrumental tracks using the UVR-MDX-NET-Inst_HQ_3 model.

1. **Status**:
   - `android:largeHeap="true"` is ENABLED.
   - **Inference Stage**: Successfully refactored to **Streaming/Chunked** processing (Frame-by-Frame STFT/ISTFT). This part is memory efficient.
   - **Decoding Stage (CRITICAL BUG)**: The `decodeAudioToPCM` function in `VocalSeparator.kt` currently uses `ArrayList<Float>` to accumulate decoded samples.
   - **Why it crashes**: Java `ArrayList<Float>` boxes every float sample. A 5-minute song results in ~26 million objects, effectively consuming ~700MB-1GB of RAM solely for decoding, causing OOM before inference even starts.

### Required Fix for Next Agent

You must rewrite `decodeAudioToPCM` in `d:\music\app\src\main\java\com\example\music\core\VocalSeparator.kt`.
**Do NOT load the whole song into RAM.**

- **Strategy**: Decode audio via `MediaCodec` -> write raw PCM bytes directly to a temporary file on disk (e.g., `temp_decoded.raw`).
- **Integration**: Update `separate()` to read chunks from this `temp_decoded.raw` file using `RandomAccessFile` or `FileChannel` instead of passing giant `FloatArray`s.

## 4. Key Files

- `d:\music\app\src\main\java\com\example\music\core\VocalSeparator.kt`: **Target for fix.**
- `d:\music\app\src\main\java\com\example\music\core\AudioProcessor.kt`: STFT/ISTFT helpers (Already supports single-frame processing).
- `d:\music\app\src\main\java\com\example\music\ui\MainViewModel.kt`: ViewModel handling logic.

## 5. Artifacts

- `task.md`: Check item `[ ] [CRITICAL] DEBUG` for strict breakdown.
- `walkthrough.md`: Updated with usage instructions.

  6.因为分离代码中写死了输出采样率为  **44100Hz** 。 如果您的 NCM 原曲采样率是  **48000Hz** （或其他较高采样率），分离出的数据在播放时被强制按 44100Hz 的速度播放，导致时长变长（约延长 8.8%）且音调变低。
