<div align="center">

# Belldandy

![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![License](https://img.shields.io/badge/license-GPLv3-blue)
[![Download](https://img.shields.io/github/downloads/Dorothy-ARM/Belldandy/total?label=download)](https://github.com/Dorothy-ARM/Belldandy/releases)
[![Latest download](https://img.shields.io/github/downloads/Dorothy-ARM/Belldandy/latest/total?label=latest%20download)](https://github.com/Dorothy-ARM/Belldandy/releases/latest)

[English](README.md) | **简体中文**

**Belldandy** 是一款面向 **英语与日语沉浸学习者** 的独立开源 Android EPUB 与有声书阅读器，基于 [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) 在 GPLv3 协议下演进维护。

它内置了我们从零自研的 **337 KiB C++20 英语端侧转写与声学对齐引擎（[Verdandi](components/verdandi/README.md)）**，搭配出版级词流对齐、双语辞典选义、Lapis-EN 制卡模板、英语排版与 TTS 策略以及分语言阅读统计；同时通过严格隔离机制，**100% 完整保留**原版日语、汉语、韩语阅读、Yomitan 查词、Anki 制卡与 Nakuru 日语有声书转写体验。

[**下载最新 ARM64 安装包（~13.5 MiB）**](https://github.com/Dorothy-ARM/Belldandy/releases/latest/download/Belldandy-release-arm64-v8a.apk) · [**全部版本**](https://github.com/Dorothy-ARM/Belldandy/releases) · [**Verdandi 引擎文档**](components/verdandi/README.md)

</div>

---

## Verdandi —— 自研 C++20 英语端侧转写与声学对齐引擎

为了告别动辄几十 MB 的通用推理框架（`onnxruntime` / `sherpa-onnx`），Belldandy 从零手写了专用 C++20 引擎 **[Verdandi](components/verdandi/README.md)**，将 Zipformer2 CTC 声学推理与精确 Viterbi 强制对齐融进单个超轻量 `arm64-v8a` 动态库：

| 维度 | Belldandy（**Verdandi**） | 上游日语（**Nakuru**） | 通用 **ONNX Runtime** |
| --- | --- | --- | --- |
| 原生引擎体积（`arm64-v8a`） | **`libverdandi.so` — 337 KiB**（16 KB 页对齐，零 ML 依赖） | `libnakuru.so` — 514 KiB | ~20+ MiB 运行时 |
| 按需下载模型包 | **`10.4 MiB`** INT8 ZipFA（`verdandi-en-v1-q8.pack`，Apache-2.0） | `75.9 MiB`（`nakuru.pack`） | ~69 MiB LibriHeavy INT8 |
| ARM64 SIMD 调度 | 运行时 CPUID 自动分派：**`I8MM (smmla)` → `DotProd (sdot)` → `NEON` → `Scalar`**（严格零 SME/SME2） | 自研原生 | 通用 |
| EPUB 原文对齐 | **两阶段流水线**：词流 DP 对齐（20 ms 词边界、英美拼写与数字归一化）+ **局部 CTC 声学补漏** | 文本转写对齐 | 需外接 |

### 实机与盲测验证数据

- **完整单人朗读长篇小说**（《银翼杀手》*Do Androids Dream of Electric Sheep?*，9 小时 12 分，骁龙 8 Elite Gen 5）：实际朗读词对齐率 **`99.70%`**（`62,332 / 62,519`），正文零 ≥ 4 秒断档，`<280 ms` / `>50 cps` / 重叠全部为 `0`。
- **全阵容多人广播剧（含音效与删减旁白）**（《哈利·波特与魔法石》，8 小时 41 分，骁龙 8 Elite Gen 5）：全书正文匹配 **`95.9%`**（`7,366 / 7,450` 条字幕，均衡档约 14 分钟完成），在嘈杂对白中声学抓回漏词的同时不幻觉编造被删旁白。
- **全新未测公版书盲测**（《圣诞颂歌》与《福尔摩斯探案集》，各 10 分钟真音频）：`0` 未匹配 / `99.53%` 跨度覆盖，全部时序硬护栏 `0` 违规。

更多架构细节、C ABI、ARM64 SIMD 编译隔离与宿主机验证测试见 [`components/verdandi/README.md`](components/verdandi/README.md)。

---

## 英语沉浸学习特性

- **离线有声书转写与原文对齐（Sasayaki + Verdandi）**：64 位 Android 上完全离线转写 `.m4b` / `.mp3` / `.opus` 英语有声书，支持低/均衡/高三档性能、断点续传、一键重新匹配（含局部声学补漏）、SRT 导出以及恢复先前字幕。
- **双语辞典精确选义**：在英语 Yomitan 弹窗中直接挑选最贴合上下文的单条释义，导出干净独立作用域的样式 HTML 到 Anki，不再塞进冗余重复的整本词典。
- **Lapis-EN 制卡预设与智能瘦身**：内置 `Lapis-EN` 字段模板（音标 IPA、所选释义、有声书原声例句音频），并在导出时自动裁剪冗余 HTML，避免触发 Android Binder 体积上限。
- **英语排版与 TTS 切句策略**：独立的英文词边界取词、软换行拼句提取、英语阅读排版策略，以及针对英文引号对话与分句优化的 TTS 切分。
- **分语言阅读统计**：独立统计全部语言、日语与英语阅读数据（英语按词数、中日韩按字数），支持每日目标、热力图、趋势对比与已删书籍历史保留。

---

## 完整保留上游功能（日语 / 汉语 / 韩语）

Belldandy 通过语言边界隔离（由 `tools/verify_hsa.py` 自动化门禁守卫），保证日语、汉语和韩语档案完整继承原版 Hoshi Reader Android 体验：

- **书架**：批量/递归导入 EPUB、自定义书架、系列分组、封面显示/模糊/隐藏、锁屏与墨水屏壁纸、音量键翻页、EPUB 导出。
- **阅读**：竖排与横排、分页/滚动/居中段落模式、自定义字体、振假名显示、全书搜索、插图画廊与音量键翻页。
- **查词**：Yomitan 词条/词频/音调/汉字辞典、弹窗递归查词、`hoshi://search` 跨应用取词、日韩词形还原、汉语等价拼音归并、在线与本地单词发音。
- **配置、外观与标注**：按语言或单本书切换配置；浅色、深色、自定义与墨水屏主题；五色高亮标注。
- **Anki 制卡**：支持 AnkiDroid 与 AnkiConnect，内置 Lapis / Kiku / Senren / Lapis-EN 预设、查重、封面、单词音频与有声书/TTS 句子音频。
- **有声书跟读（Sasayaki）**：逐句高亮、自动翻页、后台播放、延迟/倍速/增益滑块，以及基于 Nakuru 的日语离线转写。
- **TTS 朗读**：系统、在线与自托管语音，分语言记忆音色、对话独立重播、短句细分与正则发音词典。
- **同步与备份**：Google Drive 同步（兼容 Hoshi Reader iOS / Desktop 与 ッツ Reader）、ッツ bookdata 导入导出与 `.hoshi` 完整备份。

<details>
<summary>界面预览（沿用 Hoshi Reader 界面设计）</summary>

<table>
  <tr>
    <td><img src="docs/images/readme/bookshelf.jpg" alt="书架" width="100%"></td>
    <td><img src="docs/images/readme/reader-lookup-popup.jpg" alt="阅读器查词弹窗" width="100%"></td>
    <td><img src="docs/images/readme/reader-dark-theme.jpg" alt="深色阅读器" width="100%"></td>
    <td><img src="docs/images/readme/reader-eink-mode.jpg" alt="墨水屏阅读器" width="100%"></td>
  </tr>
  <tr>
    <td><img src="docs/images/readme/sasayaki-audiobook.jpg" alt="Sasayaki 有声书" width="100%"></td>
    <td><img src="docs/images/readme/reader-statistics.jpg" alt="阅读统计" width="100%"></td>
    <td><img src="docs/images/readme/reader-highlights.jpg" alt="阅读器高亮" width="100%"></td>
    <td><img src="docs/images/readme/dictionary-recursive-lookup.jpg" alt="辞典递归查词" width="100%"></td>
  </tr>
  <tr>
    <td><img src="docs/images/readme/reader-appearance-settings.jpg" alt="阅读器外观设置" width="100%"></td>
    <td><img src="docs/images/readme/dictionary-management.jpg" alt="辞典管理" width="100%"></td>
    <td><img src="docs/images/readme/anki-card-settings.jpg" alt="Anki 制卡设置" width="100%"></td>
    <td><img src="docs/images/readme/sync-settings.jpg" alt="同步设置" width="100%"></td>
  </tr>
</table>

</details>

---

## 安装、语言档案与上游同步

**迁移到 v1.0.0**

Belldandy Android v1.0.0 与 [Belldandy Desktop](https://github.com/Dorothy-ARM/Belldandy-Desktop) 统一使用标识符 `misaka.dorothy1210.belldandy`，可与旧版 Belldandy（`moe.antimony.hoshi.en`）和原版 Hoshi Reader 并存。签名证书不变，但包名变更后，Android 会分别保存新旧应用的数据。请先在旧版备份书籍和辞典，再到新版恢复，确认书库、阅读进度和辞典都正常后再卸载旧版。

- **下载安装**：前往 [GitHub Releases](https://github.com/Dorothy-ARM/Belldandy/releases) 下载签名版 ARM64 安装包（[最新版直链](https://github.com/Dorothy-ARM/Belldandy/releases/latest/download/Belldandy-release-arm64-v8a.apk)）。需 Android 8.0 及以上系统（端侧英语转写需 64 位 `arm64-v8a`）。Belldandy 使用独立包名与签名，可与原版 Hoshi Reader 并存。
- **语言档案**：选择 **日语** 档案即可使用 HSA 原版取词、弹窗、模板、字幕匹配、Nakuru 转写与统计；选择 **英语** 档案即可启用 Verdandi 离线转写、原文对齐、辞典选义、Lapis-EN 模板、英语排版与分语言统计。两者共用同一书库。
- **同步上游稳定版**：维护者可按需触发 [`sync-hsa.yml`](https://github.com/Dorothy-ARM/Belldandy/actions/workflows/sync-hsa.yml) 拉取并测试合并最新 HSA 稳定版本（仅勾选 `publish_after_checks` 且所有门禁通过时才会合入发布）。
- **更新日志与反馈**：版本演进见 [docs/CHANGELOG.md](docs/CHANGELOG.md)，建议或问题反馈请提交到本仓库 [Issues](https://github.com/Dorothy-ARM/Belldandy/issues)。

---

## 隐私与数据

Belldandy 会把导入的书籍、辞典、字体、有声书数据、转写记录、阅读进度、高亮、统计和设置全部保存在 App 本地存储中。

- **离线转写模型**：首次使用英语转写时会从 [Belldandy GitHub Releases](https://github.com/Dorothy-ARM/Belldandy/releases/tag/verdandi-models-v1) 按需下载并 SHA-256 校验 `verdandi-en-v1-q8.pack`（~10.4 MiB）；日语转写按需下载 Nakuru 运行时与模型。所有音频解码与推理均 100% 在本机离线完成。
- **无后台更新轮询与赞助入口**：Belldandy 不启用应用内更新检查与赞助页，新版本通过 GitHub Releases 手动更新。
- **可选外部联动**：仅在你主动开启时连接 Google Drive / TTU 同步、本地 AnkiDroid / AnkiConnect 或自定义在线 TTS 服务。

---

## 上游项目与鸣谢

Belldandy 基于 [HuangAntimony](https://github.com/HuangAntimony) 维护的 **[Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android)**（GPLv3）演进开发。如果你主要阅读日语或希望支持上游作者，欢迎前往[上游项目主页](https://github.com/HuangAntimony/Hoshi-Reader-Android)。

Belldandy 与 Verdandi 受益于以下开源生态：

- [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) 与 [Hoshi Reader iOS](https://github.com/Manhhao/Hoshi-Reader)：上游阅读器架构与参考实现。
- [aloudreader/zipfa-english](https://huggingface.co/aloudreader/zipfa-english) 与 [k2-fsa / Icefall](https://github.com/k2-fsa/icefall)：Verdandi 所使用的 Apache-2.0 Zipformer2 CTC 英语声学模型权重来源。
- [hoshidicts](https://github.com/Manhhao/hoshidicts) 与 [hoshidicts-kotlin-bridge](https://github.com/Manhhao/hoshidicts-kotlin-bridge)：Yomitan 辞典索引与查词支持。
- [rbook](https://github.com/DevinSterling/rbook) 与 [UniFFI](https://github.com/mozilla/uniffi-rs)：Rust EPUB 解析桥接。
- [FFmpeg](https://ffmpeg.org/)：有声书原生解码与重采样。
- [Yomitan](https://github.com/yomidevs/yomitan)、[Lapis](https://github.com/donkuri/lapis)、[AnkiDroid](https://github.com/ankidroid/Anki-Android)、[Ankiconnect Android](https://github.com/KamWithK/AnkiconnectAndroid) 与 [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader)。

---

## 许可证

本项目基于 **GNU General Public License v3.0** 发布。详情见 [LICENSE](LICENSE)。

## Star History

如果 Belldandy 或自研的 Verdandi 引擎帮到了你的英语或日语沉浸阅读，欢迎给仓库点一个 Star！

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=Dorothy-ARM/Belldandy&type=date&theme=dark&legend=top-left" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=Dorothy-ARM/Belldandy&type=date&legend=top-left" />
    <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=Dorothy-ARM/Belldandy&type=date&legend=top-left" />
  </picture>
</p>
