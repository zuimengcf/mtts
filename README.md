# mtts

一个 Android 系统级 TTS 引擎（`com.mtts.app`）。把系统默认 TTS 引擎切到 mtts 后，任何 App 的朗读请求都会路由到这里，由离线引擎在本地合成语音，全程不联网。

## 功能

- **系统级 TTS**：注册为系统语音引擎，供任意 App 调用
- **多种离线引擎**：百度、搜狗、微软嵌入式、sherpa-onnx、mili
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

模型不随 App 分发，在「模型下载」页按需安装，支持断点续传和多线程加速。

## 构建

需要 JDK 17。签名配置从环境变量读取，不随仓库分发，详见 `.github/workflows/build.yml` 的构建步骤。

推送 `v*` 标签会自动构建 release APK 并发布。

## 第三方代码与许可

仓库内含第三方桥接与封装代码，来源与许可以各文件头部注释及上游项目为准，主要包括 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）、ZipVoice，以及百度、搜狗的语音 SDK 绑定代码。

## 致谢

感谢 MultiTTS 提供的思路参考；感谢 sherpa-onnx、ZipVoice 与微软嵌入式语音 SDK 提供的离线合成能力。