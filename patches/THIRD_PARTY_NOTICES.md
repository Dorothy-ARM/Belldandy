# Third-Party Notices and Attribution

This modified fork of **Hoshi Reader Android** (`https://github.com/HuangAntimony/Hoshi-Reader-Android`, GPLv3) incorporates English deinflection data and algorithm designs adapted from **Fushi** (`https://github.com/hajisensai/Fushi`, `https://fushi.moe`).

## Fushi Notice (GPLv3 + Section 7 Additional Terms)

- **Fushi** is free and open-source software, licensed under the GNU General Public License, version 3 (GPLv3), with additional terms under Section 7 (`ADDITIONAL_TERMS.md`).
- **Official Builds of Fushi are, and will always be, free of charge.**
- **Copyright / Authors**: Fushi Authors (hajisensai, W1ght, and contributors).
- **Official Channels**:
  - https://github.com/hajisensai/Fushi
  - https://fushi.moe
- **Modification Notice**: This repository is an independent modified version of Hoshi Reader Android that adapts English deinflection tables (`en_irregular.json`) and morphological/redirect-guard logic from Fushi into `hoshidicts`. It is **not** an Official Build of Fushi or Hoshi Reader Android, and is not endorsed by the Fushi Authors or Hoshi Reader Android authors.

Affected patched files (via `patches/hoshidicts-english.patch`):
- `third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts/src/language/en/irregular_data.hpp`
- `third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts/src/language/en/deinflector.cpp`
- `third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts/src/language/en/conditions.hpp`
- `third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts/src/language/en/pos.cpp`
- `third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts/src/language/en/preprocessor.cpp`
- `third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts/src/lookup.cpp`

## English Audiobook Transcription Notices

Belldandy's on-device English audiobook transcription feature (**Verdandi**) uses a self-developed C++20 Zipformer2 inference and CTC alignment engine (`components/verdandi/`) and incorporates weights or designs from the following open-source projects:

- **aloudreader/zipfa-english** (`https://huggingface.co/aloudreader/zipfa-english`, Apache-2.0): 9.7M-parameter Zipformer2 CTC English acoustic model weights converted via `tools/verdandi/convert_model.py` into `verdandi-en-v1-q8.pack` and downloaded on demand by the user with SHA-256 verification.
- **fushi-subtitles** (`https://github.com/hajisensai/fushi-subtitles`, GPL-3.0): Adaptive Energy VAD segmentation and English cue-building rules adapted into Kotlin under `app/src/main/java/moe/antimony/hoshi/features/english/sasayaki/transcription/`.
