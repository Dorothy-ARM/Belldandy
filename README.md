<div align="center">

# Belldandy

![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![License](https://img.shields.io/badge/license-GPLv3-blue)
[![Download](https://img.shields.io/github/downloads/Dorothy-ARM/Belldandy/total?label=download)](https://github.com/Dorothy-ARM/Belldandy/releases)
[![Latest download](https://img.shields.io/github/downloads/Dorothy-ARM/Belldandy/latest/total?label=latest%20download)](https://github.com/Dorothy-ARM/Belldandy/releases/latest)

**English** | [简体中文](README.zh-CN.md)

Belldandy is an independent open-source Android EPUB & audiobook immersion reader derived from [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) (which brings [Hoshi Reader](https://github.com/Manhhao/Hoshi-Reader) to Android) under GPLv3.

It preserves the original Japanese, Chinese, and Korean reading, Yomitan lookup, Anki mining, and Nakuru audiobook transcription experience while adding dedicated English immersion features: on-device English audiobook transcription with token-stream EPUB alignment, dictionary sense selection, Lapis-EN Anki presets, English typography policies, and per-language reading statistics.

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

</div>

## Features

### Bookshelf

- Import EPUBs in batches or recursively from folders, organize custom shelves, and export EPUBs.
- Enable **Volume Keys Page Through Library** in **Settings → Behavior** to browse Books by page. If a row is too tall to fit, each press moves one row and aligns it with the bottom of the view.
- Show, blur, or hide book covers.
- Use book covers as lock-screen wallpapers or e-ink device screen savers.

### Reading

- Read vertically or horizontally in paginated mode or scroll continuously across chapters. Paragraph mode centers each page's content and adds sentence limits, optional text animation and tap-blank-to-advance.
- Download or import fonts and customize layout and furigana display.
- Search the full book, jump between chapters, and turn pages with volume keys.
- Browse illustrations fullscreen or in a gallery, with zoom, save, and share actions.

### Lookup

- Import or download Yomitan term, frequency, pitch-accent, and Kanji dictionaries, with categories and automatic updates.
- Look up words while reading, in standalone search, recursively inside definitions, or from other apps' text selections.
- In **Settings → Advanced → URL Scheme & External Lookup**, choose a profile, copy or test a `hoshi://search` link, and learn how to look up selected or shared text.
- Look up Japanese and Korean inflections, group Chinese entries with equivalent pinyin, and view Kanji stroke order.
- Sort results by frequency and customize popup styles and CSS.
- Use online or local word audio and choose recordings for playback and card creation.

### Profiles And Appearance

- Switch dictionary, reading, and Anki profiles automatically by language or assign them per book.
- Choose light, dark, or custom themes, with app-wide e-ink optimization.

### Highlights And Statistics

- Highlight passages in five colors, jump to highlights, and recolor or remove them.
- Track reading time, character/word counts, and speed with reading goals, calendar heatmaps, trend comparisons, and per-book totals.
- Edit reading records and retain statistics for deleted books.

### Anki Card Mining

- Create cards through AnkiDroid or AnkiConnect, with multiple card formats, duplicate checks, and access to existing notes.
- Use [Lapis](https://github.com/donkuri/lapis), Kiku, or Senren field presets and customize card content and tags.
- Include book covers, word audio, and audiobook or TTS sentence audio in your cards.

### Audiobook Read-Along (Sasayaki)

- Align audiobook subtitles with book text for sentence highlighting and automatic page turning, with adjustable speed, background playback and optional page-by-page playback in paragraph mode.
- Transcribe Japanese and English audiobooks on-device to generate EPUB-aligned subtitles.

### Text-To-Speech

- Use device, online, or self-hosted voices with background playback. Hoshi remembers your last source for each content language (Japanese, English, Chinese, or Korean). Each source has its own voices, speech rate, playback speed, pitch, preloading and pause settings for that language.
- Replay dialogue marked with Japanese, curly, or straight double quotes within a paragraph; optionally split long sentences at clause punctuation for finer skipping and replay.
- Customize global or book-specific pronunciation dictionaries with regex replacements and furigana readings.

### Sync And Backup

- Sync books and reading data through Google Drive, compatible with Hoshi Reader iOS, Hoshi Reader Desktop, and ッツ Reader.
- Download cloud books on demand and remove local copies independently.
- Import and export ッツ bookdata and `.hoshi` backups.

## Belldandy for Android

[Download Belldandy for ARM64](https://github.com/Dorothy-ARM/Belldandy/releases/latest/download/Belldandy-release-arm64-v8a.apk). Install over your existing signed Belldandy app. Belldandy builds are distributed manually from [GitHub Releases](https://github.com/Dorothy-ARM/Belldandy/releases) without in-app update checks or sponsor links.

Choose the Japanese profile for the original HSA selection, popup, card templates, subtitle matching, Nakuru transcription, and statistics. Choose English for on-device English audiobook transcription, token-stream EPUB alignment, sense selection, Lapis-EN, English typography presets, and per-language statistics. Both profiles share the same library. In Japanese, fetching decks and note types manually resets mappings. Updating the app does not require that step.

Maintainers can [merge the latest stable HSA release](https://github.com/Dorothy-ARM/Belldandy/actions/workflows/sync-hsa.yml) on request. The default run tests a candidate only. Select `publish_after_checks` to merge and publish after validation. Conflicts or failed checks stop the run. Official Hoshi Reader installs separately.

## Upstream Project (Hoshi Reader Android)

Belldandy is built on and tracks stable releases of [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) (GPLv3). Download the official upstream Hoshi Reader Android APK from [upstream GitHub Releases](https://github.com/HuangAntimony/Hoshi-Reader-Android/releases/latest).

Requires Android 8.0 or later (on-device English transcription requires 64-bit Android).

## Development Status

Development adds reading features and refines the Android experience.
See [docs/CHANGELOG.md](docs/CHANGELOG.md) for released changes and work under Unreleased.

## Feature Requests

Submit Belldandy ideas and bug reports in [Issues](https://github.com/Dorothy-ARM/Belldandy/issues).

## Support Development

If Hoshi helps your reading, you can support development through [GitHub Sponsors](https://github.com/sponsors/HuangAntimony) or [Ko-fi](https://ko-fi.com/huangantimony).

## Privacy And Data

Hoshi Reader Android stores imported books, dictionaries, fonts, audiobook data, reading progress, highlights, statistics, and settings locally in app storage.

Hoshi Google Drive sync uses Google Play Services sign-in, with browser OAuth when Play Services is unavailable. TTU sync uses a user-configured Google Cloud OAuth device-code flow. Both request access only to files used with the app. Anki card mining talks to AnkiDroid or the configured AnkiConnect endpoint. Online or self-hosted TTS sends narration text to the selected provider. Update checks read GitHub release metadata.

## Attribution

Hoshi Reader Android builds on this ecosystem:

- [Hoshi Reader iOS](https://github.com/Manhhao/Hoshi-Reader) as the reference implementation.
- [hoshidicts](https://github.com/Manhhao/hoshidicts) and [hoshidicts-kotlin-bridge](https://github.com/Manhhao/hoshidicts-kotlin-bridge) for Yomitan dictionary support.
- [rbook](https://github.com/DevinSterling/rbook) for EPUB parsing, connected through [UniFFI](https://github.com/mozilla/uniffi-rs).
- [FFmpeg](https://ffmpeg.org/) for native audiobook decoding and resampling.
- [Yomitan](https://github.com/yomidevs/yomitan) for dictionary format and lookup inspiration.
- [AnkiDroid](https://github.com/ankidroid/Anki-Android) for Android card creation integration.
- [Ankiconnect Android](https://github.com/KamWithK/AnkiconnectAndroid) for local audio behavior and AnkiDroid duplicate scope/checksum query references.
- [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader) for reader, statistics, and sync compatibility references.

## License

Distributed under the GNU General Public License v3.0. See [LICENSE](LICENSE) for details.

## Star History

If Hoshi Reader Android helps your reading workflow, please consider giving the project a star.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=HuangAntimony/Hoshi-Reader-Android&type=date&theme=dark&legend=top-left" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=HuangAntimony/Hoshi-Reader-Android&type=date&legend=top-left" />
    <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=HuangAntimony/Hoshi-Reader-Android&type=date&legend=top-left" />
  </picture>
</p>
