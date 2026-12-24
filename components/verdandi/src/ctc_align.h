#ifndef VERDANDI_CTC_ALIGN_H_
#define VERDANDI_CTC_ALIGN_H_

#include <cstdint>

namespace verdandi {

int32_t ctc_force_align_fp32(
    const float* log_probs,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr);

int32_t ctc_force_align_u8(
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

}  // namespace verdandi

#endif  // VERDANDI_CTC_ALIGN_H_
