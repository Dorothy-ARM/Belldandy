#ifndef VERDANDI_FBANK_H_
#define VERDANDI_FBANK_H_

#include <cstdint>

namespace verdandi {

constexpr int32_t kSampleRate = 16000;
constexpr int32_t kFrameLength = 400;
constexpr int32_t kFrameShift = 160;
constexpr int32_t kFftSize = 512;
constexpr int32_t kNumMelBins = 80;

/**
 * Exact Kaldi 80-dim log-mel Fbank (16 kHz, 25ms Povey window, 10ms shift,
 * DC removal, preemphasis 0.97, snip_edges=true, 20..8000 Hz mel bins).
 */
int32_t compute_kaldi_fbank(
    const float* pcm,
    int32_t num_samples,
    float* out_fbank,
    int32_t max_frames);

}  // namespace verdandi

#endif  // VERDANDI_FBANK_H_
