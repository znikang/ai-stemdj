# StemDJ — 自動分軌的 Android DJ App

匯入一首歌 → 在手機上自動分成 **鼓 / 貝斯 / 其他 / 人聲** → 兩個 deck 混音，可以個別靜音或 solo 每一軌，也能調音量、tempo 和 crossfader。

## 跑起來

1. 安裝 **Android Studio**（會一起裝好 SDK、NDK、CMake）。
2. 下載模型檔 `ggml-model-htdemucs-4s-f16.bin`（約 81 MB）：
   https://huggingface.co/datasets/Retrobear/demucs.cpp/tree/main
   放到 `app/src/main/assets/`。
3. 在 Android Studio 選 **Open** 開啟這個資料夾，等 Gradle sync 完成。
   第一次編譯會自動下載 demucs.cpp 和 Eigen，需要幾分鐘。
4. 用**實體手機**（arm64）執行。模擬器也能跑，但分軌會非常慢。

Android Studio 如果提示升級 AGP / Kotlin / Compose 版本，直接接受即可。

## 分軌引擎（app 內可切換）

| 引擎 | 說明 | 模型 |
|---|---|---|
| **NPU**（Snapdragon） | 同一個 ONNX 模型，透過 ONNX Runtime 的 QNN 執行模組在 Hexagon NPU 上以 fp16 執行；第一次會編譯並快取，不支援的節點與失敗時自動改用 CPU | 同下 |
| **ONNX (CPU)** | [demucs.onnx](https://github.com/sevagh/demucs.onnx)：STFT 在 C++，神經網路交給 ONNX Runtime（最佳化過的 CPU 核心，之後可接 NPU） | `htdemucs.onnx`（166 MB，CI 從官方 PyTorch 權重轉出，並與 PyTorch 結果比對） |
| **demucs.cpp** | 手寫 Eigen 實作，速度較慢 | `ggml-model-htdemucs-4s-f16.bin`（81 MB） |

兩個引擎的分軌結果分開快取（`files/stems/<歌曲>/<引擎>/`），同一首歌可以兩邊都分來比較，deck 上會顯示分軌耗時。

## 架構

```
MP3/M4A/FLAC ──MediaCodec──▶ 暫存 WAV ──C++──▶ 重取樣 44.1k ──demucs.cpp──▶ 4 個 stem WAV（快取）
                (Kotlin)                              （60 秒一段，4 秒交叉淡化）
                                                                                    │
Oboe 音訊回呼 ◀── StemEngine（2 deck × 4 stem，lock-free）◀── loadStems ◀──────────┘
```

| 位置 | 內容 |
|---|---|
| `Core/` | 純 C++17，不依賴 Android，可以在電腦上測試 |
| `Core/StemEngine` | 即時混音引擎。音訊執行緒不配置記憶體、不上鎖；track 透過 atomic 指標和 SPSC queue 交接 |
| `Core/Separator` | 分段分軌。不論歌多長，記憶體峰值都固定 |
| `Core/DemucsBackend` | 接 demucs.cpp（htdemucs，MIT 授權） |
| `app/src/main/cpp` | Oboe 音訊輸出 + JNI |
| `SeparationService.kt` | Foreground Service，離開 app 分軌也會繼續 |
| `DjViewModel.kt` / `MainActivity.kt` | Compose UI |

## 測試（在電腦上跑）

```bash
cd Tests && CXX=g++ ./run_tests.sh   # ASan+UBSan 和 TSan
```

測試涵蓋：stem 靜音/solo/音量、crossfader、seek、tempo、播到結尾自動停止、暫停和靜音時沒有爆音、分段交叉淡化的精確度、取消分軌、重取樣抗混疊、WAV 讀寫、多執行緒壓力測試。

## 目前的限制（MVP）

- **調 tempo 時音高會跟著變**（還沒有 keylock）。下一步可以加 Signalsmith Stretch（MIT 授權）。
- **還沒有 BPM 偵測、beatgrid、同步功能。**
- App 切到背景時音樂會停（背景播放需要另外一個 `mediaPlayback` service）。分軌則會在背景繼續。
- Stem 以 int16 存在記憶體，一首 5 分鐘的歌每個 deck 約 210 MB，低階手機可能會記憶體不足。
- 尚未在實機上驗證。Kotlin/Gradle 的部分在撰寫環境中無法編譯，第一次 sync 可能需要小修。

## 授權

- demucs.cpp：MIT · Eigen：MPL2 · Oboe：Apache 2.0，都可以商用。
- **不要**複製 sevagh/demucs-android 的程式碼：它是 GPL-3.0，會讓你的 app 也必須開源。
