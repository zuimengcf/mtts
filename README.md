# mtts

一个 Android 系统级 TTS 引擎（`com.mtts.app`）。把系统默认 TTS 引擎切到 mtts 后，任何 App 的朗读请求都会路由到这里，由离线引擎在本地合成语音，全程不联网。

## 功能

- **系统级 TTS**：注册为系统语音引擎，供任意 App 调用
- **多种离线引擎**：百度、搜狗、微软嵌入式、sherpa-onnx、mili、anytts
- **零样本音色克隆**：录一段音频，就能用那个音色念任何内容，不需要训练
- **语音识别**：把录音或音频文件转成文字，用于自动生成克隆用的参考文本
- **对话朗读**：长文按句朗读，多角色自动分配不同音色
- **音效与 BGM**：按关键词自动触发音效，可叠加背景音乐
- **本地网关**：提供 HTTP 接口，方便外部程序接入
- **后台常驻**：前台通知保活，随时可用

## 引擎

| 引擎 | 说明 |
|---|---|
| `bdetts` | 百度嵌入式，需导入语音包 |
| `sougou` | 搜狗离线，需导入语音包 |
| `microsoft` | 微软嵌入式语音 SDK |
| `sherpa` | sherpa-onnx 多模型（VITS / Matcha / Kokoro） |
| `zipvoice` | ZipVoice 零样本音色克隆 |
| `mili` | mili-tts 离线神经语音（苏晴 / 林溪 / 陆川，非官方移植） |
| `anytts` | anytts-zh 超轻量中文神经语音（m_q4，3.09 MB，权重随 .so 内置，无需下载；仅中文，英文转音近字朗读） |

模型不随 App 分发，在「模型下载」页按需安装，支持断点续传和多线程加速。

## 构建

需要 JDK 17。签名配置从环境变量读取，不随仓库分发，详见 `.github/workflows/build.yml` 的构建步骤。

推送 `v*` 标签会自动构建 release APK 并发布。

## 第三方代码与许可

本仓库为 Apache-2.0（见 [LICENSE](LICENSE)）。第三方来源：

| 组件 | 上游 | 位置 | 许可 |
|---|---|---|---|
| sherpa-onnx | [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | `engine/Sherpa*.kt`、`jniLibs/` | Apache-2.0 |
| ZipVoice | [k2-fsa/ZipVoice](https://github.com/k2-fsa/ZipVoice) | `ZipVoiceEngine*.kt`、`assets/zipvoice/` | Apache-2.0 |
| mili-tts | [kevinzhow/mili-tts](https://github.com/kevinzhow/mili-tts) / [chibi_tts_flutter](https://github.com/kevinzhow/chibi_tts_flutter) | `mili-jni/` → `libmili_jni.so`、`Mili*.kt` | Apache-2.0（模型可商用） |
| anytts-zh | [rgrluo/anytts-zh](https://github.com/rgrluo/anytts-zh)（衍生自 [kantiai/kanti-tts](https://github.com/kantiai/kanti-tts)） | `anytts-jni/` → `libanytts_jni.so`、`Anytts*.kt` | 代码 Apache-2.0；**权重（BZNSYP）仅限非商业科研** |
| 百度 / 搜狗 / 微软嵌入 SDK | 各家 | `Offline*Engine.kt` | 各自 SDK 条款，不随仓库分发 |
| Commons Compress | [apache/commons-compress](https://github.com/apache/commons-compress) | `app/libs/commons-compress-1.27.1.jar` | Apache-2.0 |

**anytts-zh 注意**：
- 权重基于 BZNSYP（标贝）非商业科研语料训练，**仅限非商业科研**；商用需用上游 `scripts/train_base.sh` / `finetune_voice.sh` 在合规语料重训，再用 `train/pack_c99.py` 打包 `kt_m_q4.h`。
- 仅支持纯普通话，无英文音素。`AnyttsEngine.normalizeForAnytts()` 会把英文字母逐字母转中文音近字（`OK`→`欧开`），其余不支持的字符换空格。
- 本仓库只改了 `anytts-jni/kt.c`：新增 `kt_set_speed()`（时长倍率）并把 m_q4 需要的 3 个缓冲区宏调大，其余上游原样。LICENSE / NOTICE 原文在 `anytts-jni/`。

## 云编译

原生库不在本地编（无 NDK），由 GitHub Actions 构建：

- `build.yml`：`v*` tag → release APK + GitHub Release
- `mili-jni.yml`：`mili-jni/**` 变更 → `libmili_jni.so` + release APK
- `anytts-jni.yml`：`anytts-jni/**` 变更 → NDK r27c `aarch64-linux-android24-clang` 编 `libanytts_jni.so` + release APK

## 致谢

感谢 MultiTTS 提供的思路参考；感谢 sherpa-onnx、ZipVoice、mili-tts、anytts-zh 与微软嵌入式语音 SDK 提供的离线合成能力。