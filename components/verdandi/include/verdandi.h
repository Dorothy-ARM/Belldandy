#ifndef VERDANDI_H_
#define VERDANDI_H_

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32)
#define VERDANDI_API
#else
#define VERDANDI_API __attribute__((visibility("default")))
#endif

typedef struct verdandi_handle verdandi_handle;

/** Returns the active SIMD kernel backend name ("arm64-i8mm", "arm64-dotprod", "arm64-neon", or "scalar"). */
VERDANDI_API const char* verdandi_isa_name(void);

/** Returns the last thread-local error message (empty string if none). */
VERDANDI_API const char* verdandi_error(void);

/**
 * Loads a verified `verdandi.pack` file via read-only memory mapping.
 * The returned handle is thread-safe for concurrent encoding calls from multiple worker threads.
 * Returns NULL on error (check `verdandi_error()`).
 */
VERDANDI_API verdandi_handle* verdandi_create(const char* pack_path);

/** Releases the handle and unmaps weights. Safe to call with NULL. */
VERDANDI_API void verdandi_destroy(verdandi_handle* handle);

/** Returns model metadata dimensions. */
VERDANDI_API int32_t verdandi_vocab_size(const verdandi_handle* handle);
VERDANDI_API const char* verdandi_token(const verdandi_handle* handle, int32_t token_id);
VERDANDI_API int32_t verdandi_is_quantized(const verdandi_handle* handle);

/**
 * Computes exact Kaldi 80-dim log-mel filterbank features (16 kHz, 25ms frame, 10ms shift, snip_edges=true).
 * Pass `out_fbank == NULL` to query the exact required frame count.
 * Returns number of output frames (`[num_frames, 80]`), or -1 on error.
 */
VERDANDI_API int32_t verdandi_compute_fbank(
    const float* pcm,
    int32_t num_samples,
    float* out_fbank,
    int32_t max_frames);

/**
 * Computes expected CTC output frame count `T_out = (num_fbank_frames - 7) / 2` (or 0 if < 9).
 */
VERDANDI_API int32_t verdandi_output_frames(int32_t num_fbank_frames);

/**
 * Runs ZipFA Zipformer2 encoder + CTC head on precomputed `[num_frames, 80]` Fbank features.
 * Writes `[t_out, vocab_size]` log-probabilities into `out_log_probs`.
 * Returns `t_out` on success, or -1 on error.
 */
VERDANDI_API int32_t verdandi_encode_fbank(
    const verdandi_handle* handle,
    const float* fbank,
    int32_t num_frames,
    float* out_log_probs,
    int32_t max_out_frames);

/**
 * End-to-end 16 kHz mono float PCM -> `[t_out, vocab_size]` CTC log-probabilities.
 * Returns `t_out` on success, or -1 on error.
 */
VERDANDI_API int32_t verdandi_encode_pcm(
    const verdandi_handle* handle,
    const float* pcm,
    int32_t num_samples,
    float* out_log_probs,
    int32_t max_out_frames);

/**
 * Runs exact CTC Viterbi forced alignment over `[T, V]` log-probabilities for target `tokens[0..L-1]`.
 * Outputs for each target token i in [0..L-1]:
 *   - `out_start_frame[i]`: inclusive start frame index
 *   - `out_end_frame[i]`  : exclusive end frame index
 *   - `out_llr[i]`        : mean normalized log-likelihood ratio (`log_prob[f, tok] - max_v log_prob[f, v]`)
 * Returns 1 on success, 0 if sequence cannot fit in T frames, -1 on invalid args.
 */
VERDANDI_API int32_t verdandi_ctc_force_align(
    const float* log_probs,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr);

/**
 * Same as `verdandi_ctc_force_align`, operating directly on quantized uint8 negative log-probs
 * where `log_prob ≈ -static_cast<float>(u8) / quant_scale` (default `quant_scale = 16.0f`).
 */
VERDANDI_API int32_t verdandi_ctc_force_align_u8(
    const uint8_t* neg_log_probs_u8,
    float quant_scale,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr);

#ifdef __cplusplus
}
#endif

#endif  // VERDANDI_H_
