<div align="center">

# Belldandy

![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![License](https://img.shields.io/badge/license-GPLv3-blue)
[![Download](https://img.shields.io/github/downloads/Dorothy-ARM/Belldandy/total?label=download)](https://github.com/Dorothy-ARM/Belldandy/releases)
[![Latest download](https://img.shields.io/github/downloads/Dorothy-ARM/Belldandy/latest/total?label=latest%20download)](https://github.com/Dorothy-ARM/Belldandy/releases/latest)

**English** | [简体中文](README.zh-CN.md)

**Belldandy** is an independent open-source Android EPUB & audiobook immersion reader built for **English and Japanese** immersion learners, derived from [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) under GPLv3.

It ships our self-developed **337 KiB C++20 English ASR & forced-alignment engine ([Verdandi](components/verdandi/README.md))** alongside publication-grade EPUB alignment, bilingual dictionary sense selection, Lapis-EN Anki mining, English typography & TTS policies, and per-language statistics — while preserving **100% isolated upstream parity** for Japanese, Chinese, and Korean reading, Yomitan lookup, Anki mining, and Nakuru transcription.

[**Download Latest ARM64 APK (~13.5 MiB)**](https://github.com/Dorothy-ARM/Belldandy/releases/latest/download/Belldandy-release-arm64-v8a.apk) · [**All Releases**](https://github.com/Dorothy-ARM/Belldandy/releases) · [**Verdandi Engine Docs**](components/verdandi/README.md)

</div>

---

## Verdandi — Built-in C++20 English ASR & Forced Alignment Engine

Instead of bundling a bloated generic ML runtime (`onnxruntime` / `sherpa-onnx`), Belldandy powers offline English audiobook transcription with **[Verdandi](components/verdandi/README.md)** — a purpose-built C++20 Zipformer2 CTC + Viterbi forced-alignment engine written from scratch for Android `arm64-v8a`:

| Component | Belldandy (**Verdandi**) | Upstream Japanese (**Nakuru**) | Generic **ONNX Runtime** |
| --- | --- | --- | --- |
| Native engine binary (`arm64-v8a`) | **`libverdandi.so` — 337 KiB** (16 KB aligned, zero ML deps) | `libnakuru.so` — 514 KiB | ~20+ MiB runtime |
| On-demand model pack | **`10.4 MiB`** INT8 ZipFA (`verdandi-en-v1-q8.pack`, Apache-2.0) | `75.9 MiB` (`nakuru.pack`) | ~69 MiB LibriHeavy INT8 |
| ARM64 SIMD dispatch | Runtime CPUID: **`I8MM (smmla)` → `DotProd (sdot)` → `NEON` → `Scalar`** (strict zero SME/SME2) | Custom native | Generic |
| EPUB alignment | **2-pass**: token-stream DP (20 ms word timing, UK/US & number normalization) + **local CTC Viterbi acoustic gap refinement** | Transcript alignment | External |

### Verified Real-Audiobook Benchmarks

- **Full-length unabridged novel** (*Do Androids Dream of Electric Sheep?*, 9h 12m on Snapdragon 8 Elite Gen 5): **99.70%** of spoken novel words aligned (`62,332 / 62,519`), `0` missing body gaps ≥ 4 s, `0` `<280 ms` / `>50 cps` / overlap violations.
- **Full-Cast audio drama with sound effects & abridged narration** (*Harry Potter and the Philosopher's Stone*, 8h 41m on Snapdragon 8 Elite Gen 5): **95.9%** of printed book text (`7,366 / 7,450` matched cues, ~14 min on Balanced), recovering noisy dialogue acoustically without hallucinating omitted narration tags.
- **Blind unseen-book tests** (*A Christmas Carol* & *The Adventures of Sherlock Holmes*, 10 min each): `0` unmatched segments / `99.53%` spanned text, `0` timing invariant violations.

See [`components/verdandi/README.md`](components/verdandi/README.md) for C API details, SIMD kernel isolation, and host verification tests.

---

## English Immersion Features

- **Offline Audiobook Transcription & EPUB Alignment (Sasayaki + Verdandi)**: Transcribe `.m4b` / `.mp3` / `.opus` English audiobooks completely offline on 64-bit Android with Low / Balanced / High worker profiles, checkpointed pause/resume, one-tap re-matching with acoustic gap refinement, SRT export, and previous subtitle restoration.
- **Bilingual Dictionary Sense Selection**: Pick the exact context-appropriate sense inside English Yomitan popups and export clean, scoped single-sense HTML directly into Anki without bulky duplicate dictionaries.
- **Lapis-EN Anki Presets & Smart Export**: Built-in `Lapis-EN` card preset with IPA, selected sense, audiobook sentence audio, and automatic compact export trimming to avoid Android Binder size-limit failures.
- **English Typography & TTS Segmentation**: Dedicated English word-boundary lookup, soft-wrap sentence extraction, readability typography policies, and quote/clause-aware English TTS segmentation.
- **Per-Language Reading Statistics**: Track Japanese, English, and All Languages independently with word counts for English, character counts for CJK, daily goals, heatmaps, and retained history for deleted books.

---

## Full Upstream Capabilities (Japanese / Chinese / Korean)

Belldandy strictly isolates all English code behind effective language `en` (guarded by `tools/verify_hsa.py`) so Japanese, Chinese, and Korean profiles retain the complete upstream Hoshi Reader Android experience:

- **Bookshelf**: Batch/folder EPUB import, custom shelves, series grouping, cover display/blur/hide, lock-screen / e-ink cover wallpapers, volume-key library paging, and EPUB export.
- **Reading**: Vertical and horizontal layout, paginated / continuous / centered paragraph modes, custom fonts, furigana controls, full-book search, illustration gallery, and volume-key page turns.
- **Lookup**: Yomitan term, frequency, pitch-accent, and Kanji dictionaries; recursive popup lookups; `hoshi://search` URL scheme & cross-app text selection; Japanese/Korean inflection handling; Chinese pinyin grouping; online and local word audio.
- **Profiles, Themes & Highlights**: Per-language or per-book profiles; light, dark, custom, and e-ink themes; five-color highlights with jump/recolor/remove.
- **Anki Mining**: AnkiDroid and AnkiConnect integration with Lapis, Kiku, Senren, and Lapis-EN presets, duplicate checks, covers, word audio, and audiobook/TTS sentence audio.
- **Audiobook Read-Along (Sasayaki)**: Sentence highlighting, automatic page turning, background playback, delay/speed/gain sliders, and Japanese on-device transcription via Nakuru.
- **Text-To-Speech**: Device, online, and self-hosted voices with per-language voice memory, dialogue replay, optional clause splitting, and regex pronunciation dictionaries.
- **Sync & Backup**: Google Drive sync (compatible with Hoshi Reader iOS, Hoshi Reader Desktop, and ッツ Reader), TTU bookdata import/export, and `.hoshi` backups.

<details>
<summary>UI Preview (shared Hoshi Reader interface)</summary>

<table>
  <tr>
    <td><img src="docs/images/readme/bookshelf.jpg" alt="Bookshelf" width="100%"></td>
    <td><img src="docs/images/readme/reader-lookup-popup.jpg" alt="Reader lookup popup" width="100%"></td>
    <td><img src="docs/images/readme/reader-dark-theme.jpg" alt="Dark reader" width="100%"></td>
    <td><img src="docs/images/readme/reader-eink-mode.jpg" alt="E-ink reader" width="100%"></td>
  </tr>
  <tr>
    <td><img src="docs/images/readme/sasayaki-audiobook.jpg" alt="Sasayaki audiobook" width="100%"></td>
    <td><img src="docs/images/readme/reader-statistics.jpg" alt="Reader statistics" width="100%"></td>
    <td><img src="docs/images/readme/reader-highlights.jpg" alt="Reader highlights" width="100%"></td>
    <td><img src="docs/images/readme/dictionary-recursive-lookup.jpg" alt="Dictionary recursive lookup" width="100%"></td>
  </tr>
  <tr>
    <td><img src="docs/images/readme/reader-appearance-settings.jpg" alt="Reader appearance settings" width="100%"></td>
    <td><img src="docs/images/readme/dictionary-management.jpg" alt="Dictionary management" width="100%"></td>
    <td><img src="docs/images/readme/anki-card-settings.jpg" alt="Anki card settings" width="100%"></td>
    <td><img src="docs/images/readme/sync-settings.jpg" alt="Sync settings" width="100%"></td>
  </tr>
</table>

</details>

---

## Installation, Profiles & Upstream Sync

**Migrating to v1.0.0**

Belldandy Android v1.0.0 shares the identifier `misaka.dorothy1210.belldandy` with [Belldandy Desktop](https://github.com/Dorothy-ARM/Belldandy-Desktop). It installs alongside older Belldandy builds (`moe.antimony.hoshi.en`) and official Hoshi Reader. The signing certificate stays the same, but Android keeps the apps' data separate. Back up your books and dictionaries in the old app, restore them in the new app, and check your library, reading progress and dictionaries before uninstalling the old app.

- **Download**: Get the signed ARM64 APK from [GitHub Releases](https://github.com/Dorothy-ARM/Belldandy/releases) ([latest direct link](https://github.com/Dorothy-ARM/Belldandy/releases/latest/download/Belldandy-release-arm64-v8a.apk)). Requires Android 8.0 or later (on-device English transcription requires 64-bit `arm64-v8a` Android). Belldandy uses its own application ID/signature and can be installed side-by-side with official Hoshi Reader Android.
- **Language Profiles**: Select the **Japanese** profile for original HSA selection, popup, templates, subtitle matching, Nakuru transcription, and statistics. Select **English** for Verdandi offline transcription, EPUB alignment, sense selection, Lapis-EN, English typography, and per-language statistics. Both share the same library.
- **Tracking Upstream Releases**: Maintainers can trigger [`sync-hsa.yml`](https://github.com/Dorothy-ARM/Belldandy/actions/workflows/sync-hsa.yml) on demand to test-merge the latest stable Hoshi Reader Android tag (`publish_after_checks` merges and publishes only after all isolation and build gates pass).
- **Changelog & Issues**: See [docs/CHANGELOG.md](docs/CHANGELOG.md) for release history, and report Belldandy issues or feature requests in [Issues](https://github.com/Dorothy-ARM/Belldandy/issues).

---

## Privacy & Data

Belldandy stores imported books, dictionaries, fonts, audiobook data, transcripts, reading progress, highlights, statistics, and settings locally in app storage.

- **Offline transcription models**: On first use, English transcription downloads the SHA-256-verified `verdandi-en-v1-q8.pack` (~10.4 MiB) from [Belldandy GitHub Releases](https://github.com/Dorothy-ARM/Belldandy/releases/tag/verdandi-models-v1); Japanese transcription downloads Nakuru runtime/model files on demand. All audio decoding and inference run 100% locally on device.
- **No background update polling or sponsor links**: Belldandy disables in-app update checks and sponsor UI; updates are installed manually from GitHub Releases.
- **Optional external integrations**: Google Drive / TTU sync connects only when enabled by the user; Anki mining talks to local AnkiDroid or a user-configured AnkiConnect endpoint; online/self-hosted TTS sends text only to the provider you configure.

---

## Upstream & Attribution

Belldandy is derived from **[Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android)** (GPLv3) by [HuangAntimony](https://github.com/HuangAntimony). If you primarily read Japanese or want to support upstream development, please check out the [upstream project](https://github.com/HuangAntimony/Hoshi-Reader-Android).

Belldandy and Verdandi build on this open-source ecosystem:

- [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) & [Hoshi Reader iOS](https://github.com/Manhhao/Hoshi-Reader) — upstream reader architecture and reference implementation.
- [aloudreader/zipfa-english](https://huggingface.co/aloudreader/zipfa-english) & [k2-fsa / Icefall](https://github.com/k2-fsa/icefall) — Apache-2.0 Zipformer2 CTC English acoustic model weights converted for Verdandi.
- [hoshidicts](https://github.com/Manhhao/hoshidicts) & [hoshidicts-kotlin-bridge](https://github.com/Manhhao/hoshidicts-kotlin-bridge) — Yomitan dictionary indexing and lookup engine.
- [rbook](https://github.com/DevinSterling/rbook) & [UniFFI](https://github.com/mozilla/uniffi-rs) — Rust EPUB parser bridge.
- [FFmpeg](https://ffmpeg.org/) — native audiobook decoding and resampling.
- [Yomitan](https://github.com/yomidevs/yomitan), [Lapis](https://github.com/donkuri/lapis), [AnkiDroid](https://github.com/ankidroid/Anki-Android), [Ankiconnect Android](https://github.com/KamWithK/AnkiconnectAndroid), and [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader).

---

## License

Distributed under the **GNU General Public License v3.0**. See [LICENSE](LICENSE) for details.

## Star History

If Belldandy or Verdandi helps your English or Japanese immersion reading, consider starring the repository!

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=Dorothy-ARM/Belldandy&type=date&theme=dark&legend=top-left" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=Dorothy-ARM/Belldandy&type=date&legend=top-left" />
    <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=Dorothy-ARM/Belldandy&type=date&legend=top-left" />
  </picture>
</p>
