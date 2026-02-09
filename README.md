# 椒小盐 (PepperSalt) - Music Tool

[English Version Below](#english-version)

## 📖 项目简介 (Introduction)

**椒小盐** 是一款专为音乐爱好者打造的 Android 本地音乐管理与处理工具。它集成了 NCM 格式解密、人声分离（伴奏生成）以及音乐标签管理等功能，旨在帮助用户轻松管理和享受高质量音乐。

## ✨ 主要功能 (Features)

*   **NCM 格式转换**: 自动解密并转换 NCM 格式音乐为 FLAC 或 MP3 格式。
*   **智能人声分离**: 基于 **MDX-Net** 模型，在本地高效分离人声与伴奏，生成高质量的 Instrumental 音频。
*   **音乐标签补全**: 自动匹配和补全音乐的元数据（歌名、歌手、专辑、封面、歌词等）。
*   **本地隐私优先**: 所有处理均在本地设备运行，无需上传文件，保护您的隐私。
*   **自动化流程**: 支持后台自动扫描和处理新添加的音乐文件。

## 🚀 快速开始 (Getting Started)

### 安装 (Installation)
1.  下载最新的 APK 安装包并安装到您的 Android 设备。
2.  授予应用必要的文件读写权限。

### 使用 (Usage)
1.  **选择文件夹**: 点击“选择文件夹”按钮，指定包含音乐文件的目录。
2.  **自动转换**: 开启“自动 NCM 转换”开关，应用将自动识别并转换目录下的 NCM 文件。
3.  **生成伴奏**: 
    *   在文件列表中，点击已完成转换的歌曲旁边的“生成伴奏”按钮。
    *   或者开启“自动人声分离”开关，应用将自动为所有歌曲生成伴奏。
    *   *注意：如果“converted”文件夹中已存在同名伴奏文件，系统将自动跳过生成。*

## 🛠️ 技术栈 (Tech Stack)

*   **语言**: Kotlin
*   **UI 框架**: Jetpack Compose
*   **音频处理**: OnnxRuntime (MDX-Net), MediaCodec
*   **元数据管理**: Jaudiotagger

---

<a id="english-version"></a>

# 椒小盐 (PepperSalt) - Music Tool

## 📖 Introduction

**PepperSalt** is a local music management and processing tool designed for Android users. It integrates NCM format decryption, vocal separation (accompaniment generation), and music tag management, helping users easily manage and enjoy high-quality music.

## ✨ Features

*   **NCM Format Conversion**: Automatically decrypts and converts NCM format music to FLAC or MP3.
*   **Smart Vocal Separation**: Powered by the **MDX-Net** model, efficiently separates vocals from potential accompaniment locally, generating high-quality instrumental audio.
*   **Music Tag Completion**: Automatically matches and completes music metadata (Title, Artist, Album, Cover, Lyrics, etc.).
*   **Privacy First**: All processing runs locally on your device; no files are uploaded, ensuring your privacy.
*   **Automated Workflow**: Supports background scanning and processing of newly added music files.

## 🚀 Getting Started

### Installation
1.  Download the latest APK and install it on your Android device.
2.  Grant the necessary file storage permissions.

### Usage
1.  **Select Folder**: Click the "Select Folder" button to verify the directory containing your music files.
2.  **Auto Convert**: Enable "Auto NCM Convert", and the app will automatically recognize and convert NCM files in the directory.
3.  **Generate Accompaniment**:
    *   Click the "Generate Accompaniment" button next to a converted song in the file list.
    *   Or enable "Auto Vocal Separation" to automatically generate accompaniments for all songs.
    *   *Note: If an instrumental file with the same name already exists in the "converted" folder, the system will skip generation.*

## 🛠️ Tech Stack

*   **Language**: Kotlin
*   **UI Framework**: Jetpack Compose
*   **Audio Processing**: OnnxRuntime (MDX-Net), MediaCodec
*   **Metadata Management**: Jaudiotagger

## 📄 License

This project is open-sourced under the MIT License.
