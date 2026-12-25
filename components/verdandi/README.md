# Verdandi — On-Device C++20 English ASR & CTC Forced Alignment Engine

**Verdandi** is Belldandy's self-developed, zero-ML-framework C++20 engine for offline English audiobook transcription and local CTC acoustic forced alignment on Android (`arm64-v8a`) and desktop hosts.

Designed specifically to run the [ZipFA English](https://huggingface.co/aloudreader/zipfa-english) (`Zipformer2` non-streaming CTC) model at high speed inside a tiny binary footprint, Verdandi eliminates ONNX Runtime and `sherpa-onnx` completely while exposing both frame-level CTC decoding and exact Viterbi forced alignment through a minimal C ABI.

---

## Key Highlights

- **Tiny binary & model footprint**:
  - Stripped Android `arm64-v8a` library `libverdandi.so`: **337 KiB** (`344,768 B`, 16 KB page-aligned, static `libstdc++`, zero non-system `DT_NEEDED` dependencies — ~35% smaller than `libnakuru.so` at 514 KiB and ~60× smaller than ONNX Runtime).
  - INT8 weight-quantized English model pack (`verdandi-en-v1-q8.pack`): **10.4 MiB** (`10,898,176 B`, SHA-256 verified, downloaded on demand).
- **Hand-written ARM64 SIMD kernels with runtime CPUID dispatch**:
  - Automatic backend selection via `getauxval(AT_HWCAP / AT_HWCAP2)`: **`arm64-i8mm`** (`smmla`) → **`arm64-dotprod`** (`sdot`) → **`arm64-neon`** → **`scalar`**.
  - Strict per-translation-unit ISA flag isolation (`-march=armv8.2-a+dotprod` and `-march=armv8.2-a+dotprod+i8mm` applied only to their respective kernel files, no cross-TU LTO).
  - **Zero SME / SME2 instructions**: prevents `SIGILL` traps on Android 15–17 / Snapdragon 8 Elite (Oryon) devices when executing inside worker threads.
- **Exact Kaldi Fbank + Zipformer2 + CTC Viterbi Forced Alignment in one C API**:
  - Native 80-dim Kaldi log-mel filterbank (`16 kHz`, 25 ms window, 10 ms shift, `snip_edges=true`).
  - Thread-safe read-only `mmap` model handle (`verdandi_handle*`) supporting multi-worker parallel chunk encoding with bounded per-thread workspace pools.
  - Exact CTC Viterbi forced alignment (`verdandi_ctc_force_align` / `verdandi_ctc_force_align_u8`) outputting frame-accurate token spans and per-token normalized log-likelihood ratio (LLR) scores for local acoustic gap refinement.
- **Verified numeric & real-audiobook accuracy**:
  - Host reference parity against PyTorch / ONNX golden fixtures: FP32 cosine similarity `1.0000000`, INT8 cosine similarity `0.9999922`.
  - Paired with Belldandy's two-pass token-stream aligner (`EnglishTranscriptTokenAligner` + `EnglishAcousticGapRefiner`):
    - *Do Androids Dream of Electric Sheep?* (9h12m unabridged solo novel, SM8850): **99.70%** of spoken book words aligned, 0 missing body gaps ≥ 4 s.
    - *Harry Potter and the Philosopher's Stone* (8h41m Full-Cast audio drama, SM8850): **95.9%** of book text (`7,366 / 7,450` matched cues, ~14 min on Balanced), 0 `<280 ms` / `>50 cps` / overlap violations.
    - Unseen blind tests (*A Christmas Carol* & *The Adventures of Sherlock Holmes*): `0` unmatched segments / `99.53%` spanned text, `0` invariant violations.

---

## Architecture & Source Layout

```text
components/verdandi/
├── CMakeLists.txt                   # C++20 build, per-TU ARM64 ISA isolation, 16 KB page alignment
├── include/
│   └── verdandi.h                   # Minimal C ABI (JNA / JNI / C / C++ friendly)
├── src/
│   ├── pack.h / pack.cpp            # Read-only mmap binary weight pack loader & validator
│   ├── fbank.h / fbank.cpp          # Exact 80-dim Kaldi log-mel filterbank (16 kHz)
│   ├── zipformer2.h / zipformer2.cpp# Non-streaming Zipformer2 encoder, ConvNeXt embed, CTC head & workspace pool
│   ├── ctc_align.h / ctc_align.cpp  # Exact CTC Viterbi forced alignment + per-token LLR scoring (fp32 & u8)
│   ├── verdandi_api.cpp             # C API entry points, thread-local error state, runtime ISA query
│   └── kernels/
│       ├── fast_math.h              # Vectorized NEON exp / tanh / softplus / swish approximations
│       ├── gemm.h                   # Runtime CPUID dispatcher (I8MM -> DotProd -> NEON -> Scalar)
│       ├── gemm_arm64_i8mm.cpp      # ARMv8.6-A smmla INT8 matmul kernels
│       ├── gemm_arm64_dotprod.cpp   # ARMv8.2-A sdot INT8 matmul kernels
│       ├── gemm_arm64_neon.cpp      # Baseline ARMv8-A NEON FP32/INT8 kernels
│       └── gemm_scalar.cpp          # Portable C++20 scalar reference backend (x86_64 / host tests)
└── tests/
    └── test_verdandi.cpp            # Host C++20 verification suite (Fbank, FP32/Q8 parity, CTC alignment)
```

Model conversion tooling lives in [`tools/verdandi/convert_model.py`](../../tools/verdandi/convert_model.py) and Android integration lives under [`app/src/main/java/moe/antimony/hoshi/features/english/sasayaki/transcription/`](../../app/src/main/java/moe/antimony/hoshi/features/english/sasayaki/transcription/).

---

## C API Overview

All public symbols are declared in [`include/verdandi.h`](include/verdandi.h):

| Function | Purpose |
| --- | --- |
| `verdandi_isa_name()` | Returns active runtime SIMD backend (`"arm64-i8mm"`, `"arm64-dotprod"`, `"arm64-neon"`, or `"scalar"`). |
| `verdandi_create(pack_path)` / `verdandi_destroy(handle)` | Memory-maps a verified `.pack` model into a thread-safe handle. |
| `verdandi_vocab_size(handle)` / `verdandi_token(handle, id)` / `verdandi_is_quantized(handle)` | Inspects loaded model metadata and SentencePiece token table. |
| `verdandi_compute_fbank(...)` / `verdandi_output_frames(n)` | Computes exact 80-dim Kaldi Fbank features and queries output CTC frame count (`(n - 7) / 2`, 20 ms frame shift). |
| `verdandi_encode_pcm(...)` / `verdandi_encode_fbank(...)` | Encodes 16 kHz mono float PCM or precomputed Fbank into `[T_out, vocab_size]` CTC log-probabilities. |
| `verdandi_ctc_force_align(...)` / `verdandi_ctc_force_align_u8(...)` | Runs exact CTC Viterbi forced alignment and returns per-token `[start_frame, end_frame)` and normalized LLR scores. |
| `verdandi_error()` | Returns the last thread-local error message. |

---

## Building & Running Host Tests

Verdandi builds automatically for Android (`arm64-v8a` / `x86_64` in debug, selected `releaseAbi` in release) via the `BuildVerdandiTask` Gradle task in [`app/build.gradle.kts`](../../app/build.gradle.kts). To build and run the standalone C++20 host test suite on Linux / macOS / Windows:

```bash
cmake -S components/verdandi -B build-verdandi -DVERDANDI_BUILD_TESTS=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-verdandi --target test_verdandi
./build-verdandi/test_verdandi <golden_fixture.bin> <fp32.pack> <q8.pack>
```

To verify zero SME/SME2 leakage and exact ISA isolation on an Android `arm64-v8a` release build, inspect the compiled objects and `libverdandi.so` with `llvm-objdump` (expect `smmla` only in `gemm_arm64_i8mm.cpp.o`, `sdot` only in `gemm_arm64_dotprod.cpp.o` / `i8mm`, and zero `smstart`/`smstop`/`fmopa` instructions across the entire `.so`).

---

## Attribution & License

- **Engine source code**: Licensed under **GPLv3** as part of [Belldandy](../../README.md) (see [`LICENSE`](../../LICENSE)).
- **Model architecture & weights**: The bundled English model pack (`verdandi-en-v1-q8.pack`) is converted from [`aloudreader/zipfa-english`](https://huggingface.co/aloudreader/zipfa-english) (based on [k2-fsa / Icefall](https://github.com/k2-fsa/icefall) Zipformer2 CTC), licensed under **Apache-2.0**.
