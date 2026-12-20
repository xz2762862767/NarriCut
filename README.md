# NarriCut

**纯本地、离线运行的影视解说成片工具（Android，arm64）**  
不调用大模型、不需要 API Key、安装包不申请联网权限。上传一段视频，自动提取视频原声文案、配音、加字幕并渲染成片。

> 当前版本：**v3.0.0**（versionCode 12，Android 8.0+，arm64-v8a）  
> 开源协议：MIT（见 [LICENSE](LICENSE)）  
> 作者 QQ：738631760　官方交流群：626563174

---

## 下载

- **APK 安装包（约 211MB）**：  
  [NarriCut-v3.0.0.apk](https://github.com/xz2762862767/NarriCut/releases/download/v3.0.0/NarriCut-v3.0.0.apk)  
  所有版本见 [Releases](https://github.com/xz2762862767/NarriCut/releases)。
- **源码**：  
  `git clone https://github.com/xz2762862767/NarriCut.git`

安装要求：Android 8.0 及以上，arm64-v8a 手机；首次生成时会释放离线模型，请预留约 500MB 可用空间。  
SHA-256 见 Release 页面附件说明。

---

## 功能

- **视频原声文案提取（离线 ASR）**：内置 SenseVoice-Small 中英日韩粤 int8 模型，自动把视频里的原声对白转成带标点的文案。
- **只用视频原声文案成稿**：长视频且原声充足时，解说词直接采用原声文案本身，**不添加“先看原声 / 原声里说 / 注意这句台词”等任何串词，也不掺入模板句**；只在超长句处按原话拆句，不改字、不加字。
- **时间轴同步**：原声按安静点切段（约 5~10 秒）并裁掉段首尾静音，每句话记录在原视频中的起止时间；逐句按原时间窗口微调配音语速并落位，字幕跟随配音实际起止时间显示。
- **短视频 / 无原声时画面智能解说**：短视频（≤25 秒）、纯音乐或原声很少时，自动根据画面场景（雪景冬日、双人温馨互动、城市高楼、人海人群、自然草木等）生成完整解说词；雪地玩闹类短视频自动匹配走心温情氛围，不再生硬套用悬疑 / 热血文案。
- **干净画面**：成片只保留底部居中字幕，不显示顶部标题卡和水印。
- **内置离线神经网络配音**：标准女声（MeloTTS，MIT）、甜美女声（小雅）、元气少女（刻晴）、沉稳男声（Chaowen，CC0），以及系统语音兜底；全部支持试听。
- **AI 精准解说（可选，联网）**：填写智谱等 OpenAI 兼容视觉模型 API Key 后可拉取/选择模型（推荐 `glm-4.6v-flash` 免费视觉模型），按画面帧真正理解人物、动作、场景和事件，生成带画面时间戳的精准解说词，并按对应画面时间点对齐配音（支持选错模型时自动回退 glm-4.6v-flash）。
- **7 种解说风格**：爆款悬疑、热血燃向、走心温情、搞笑吐槽、镜头拉片、甜宠嗑糖、名场面盘点。
- **交叉式解说 / 字幕模式**：默认交叉式，原声与旁白交替；字幕可选显示解说字幕 / 不显示文案 / 同步原文字幕。
- **成片渲染**：MediaCodec 解码 + OpenGL ES 2 画面合成 + MediaCodec H.264 编码，1080×1920 / 1920×1080，30fps；干净的深色渐变背景，字幕居中放在下方，带半透明底板。
- **UI**：底部三 Tab（创作 / 作品 / 设置），首页顶部「成片预览」内嵌播放器，生成完成即可直接看片；支持保存相册、分享、作品库、音色试听。
- **隐私**：全程离线，无网络权限；视频与成片只保存在本机。

## 工作流程

```
上传视频
  → 离线语音识别（SenseVoice）→ 带时间戳的原声文案
        ├─ 识别到清晰人声：原声文案直接作为解说词（不加串词）→ 逐句配音（按原时间窗口微调语速）→ 按原时间轴落位
        └─ 短视频 / 无清晰人声 / 原声很少：画面场景智能分析（雪景 / 双人温馨 / 城市 / 人海 / 自然）+ 补充看点 → 自动生成完整解说词 → 逐句配音 → 补尾对齐
  → 原声压低混音（原声文案模式 ≤10%，避免双声道叠字）
  → OpenGL 渲染画面 / 居中字幕（不显示标题卡与水印）
  → 封装 MP4 入库（作品库 / 保存相册 / 分享）
```

## 目录结构

```
AndroidManifest.xml
build.sh                     手动构建脚本（aapt2 + javac + d8 + apksigner）
assets/
  index.html app.js style.css WebView 界面
  tts/{melo,xiaoya,keqing,chaowen}/ 内置配音模型（fetch_deps.sh 生成）
  asr/sensevoice/            内置语音识别模型（fetch_deps.sh 生成）
java/com/antigem/filmtalk/
  MainActivity.java          WebView 与 Native 桥
  FilmEngine.java            生成总流程
  SpeechExtractor.java       SenseVoice 离线识别 + 时间戳切句
  VideoAnalyzer.java         抽帧 / 人脸 / 场景标签 / 响度包络
  ScriptEngine.java          原声成稿 / 无原声场景+看点文案
  LocalTts.java              sherpa-onnx VITS 离线配音
  TtsSynthesizer.java        系统 TTS 兜底
  AudioMixer.java            时间轴对齐 / 混音 / AAC / 封装
  VideoComposer.java         OpenGL ES 字幕画面渲染 + H.264 编码
  PlayerActivity.java        全屏播放
  ...
preview/                     浏览器 mock 预览与截图测试（非 APK 运行所需）
scripts/fetch_deps.sh        下载构建依赖（AAR / Kotlin / 三个离线模型）
```

## 构建

环境要求：

- Linux / Termux（aarch64 或其它可运行 d8 的环境）
- JDK 17+（`javac`、`keytool`）
- Android build-tools：`aapt2`、`d8`、`apksigner`
- `android.jar`（API 34 桩包），放到 `build/android.jar`
- `bash`、`curl`、`unzip`、`zip`、`tar`、`bzip2`

步骤：

```bash
# 1. 下载 sherpa-onnx AAR / Kotlin stdlib / 三个离线模型到 vendor 与 assets
bash scripts/fetch_deps.sh

# 2. 构建并签名（生成 NarriCut.apk；首次会自动生成 build/NarriCut.keystore）
bash build.sh
```

> 模型体积较大（语音识别约 230MB），首次构建需要一些时间。仓库不包含模型文件与第三方二进制，均由脚本下载。

## 第三方组件与模型

| 组件 | 用途 | 许可 |
| --- | --- | --- |
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 2.0.4 | 离线语音识别 / TTS 运行时（JNI） | Apache-2.0 |
| [Kotlin stdlib](https://kotlinlang.org/) 2.1.0 | sherpa-onnx AAR 运行时依赖 | Apache-2.0 |
| [MeloTTS 中文模型](https://huggingface.co/myshell-ai/MeloTTS-Chinese)（sherpa-onnx int8 转换） | 标准女声 | MIT |
| [Piper Chaowen 中文模型](https://huggingface.co/rhasspy/piper-voices)（sherpa-onnx int8 转换） | 沉稳男声 | CC0 |
| [SenseVoice-Small 2024-07-17 int8](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17) | 离线语音识别 | 见模型仓库说明 |

## 已知限制

- 仅支持 arm64-v8a，Android 8.0 及以上。
- 纯本地离线运行，不使用大模型；识别不到人声的视频只能按画面场景与补充看点生成解说词。
- 离线 ASR 对强背景音乐、方言、多人重叠对白可能存在错字或漏字；解说文案与时间轴的质量受识别结果影响。
- 原声文案模式下，配音由神经网络语音重新朗读；若某句配音明显长于原时间窗口，下一句会顺延 50ms，极端情况下末尾可能略微超出原片时长（末帧定格）。
- 长视频（>60 秒）识别、配音和 1080p 渲染耗时较长，建议保持 App 在前台并选择合适的目标时长。

## 联系与交流

- 作者 QQ：**738631760**
- 官方交流群：**626563174**
- 开源地址：<https://github.com/xz2762862767/NarriCut>

欢迎 Star、提 Issue、提交 PR。
