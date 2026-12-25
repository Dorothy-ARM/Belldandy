#include "ctc_align.h"

#include <algorithm>
#include <cmath>
#include <limits>
#include <vector>

namespace verdandi {

namespace {

template <typename EmitFn, typename FrameMaxFn>
int32_t ctc_force_align_impl(
    EmitFn emit,
    FrameMaxFn frame_max,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr) {
    if (num_frames <= 0 || vocab_size <= 0 || num_tokens <= 0 ||
        tokens == nullptr || out_start_frame == nullptr || out_end_frame == nullptr ||
        blank_id < 0 || blank_id >= vocab_size) {
        return -1;
    }

    int32_t min_frames = num_tokens;
    for (int32_t i = 0; i < num_tokens; ++i) {
        if (tokens[i] < 0 || tokens[i] >= vocab_size || tokens[i] == blank_id) return -1;
        if (i > 0 && tokens[i] == tokens[i - 1]) ++min_frames;
    }
    if (min_frames > num_frames) return 0;

    const int32_t S = 2 * num_tokens + 1;
    constexpr float kNegInf = -1e30f;

    std::vector<int32_t> state_tok(static_cast<size_t>(S), blank_id);
    std::vector<uint8_t> can_skip(static_cast<size_t>(S), 0);
    for (int32_t i = 0; i < num_tokens; ++i) {
        const int32_t s = 2 * i + 1;
        state_tok[s] = tokens[i];
        if (i > 0 && tokens[i] != tokens[i - 1]) {
            can_skip[s] = 1;
        }
    }

    std::vector<float> prev_dp(static_cast<size_t>(S), kNegInf);
    std::vector<float> cur_dp(static_cast<size_t>(S), kNegInf);
    std::vector<uint8_t> backptr(static_cast<size_t>(num_frames) * S, 0);

    prev_dp[0] = emit(0, blank_id);
    prev_dp[1] = emit(0, tokens[0]);

    for (int32_t t = 1; t < num_frames; ++t) {
        std::fill(cur_dp.begin(), cur_dp.end(), kNegInf);
        uint8_t* bp_t = backptr.data() + static_cast<size_t>(t) * S;

        // State 0 can only stay in state 0
        if (prev_dp[0] > kNegInf * 0.5f) {
            cur_dp[0] = prev_dp[0] + emit(t, blank_id);
            bp_t[0] = 0;
        }

        for (int32_t s = 1; s < S; ++s) {
            float best = prev_dp[s];
            uint8_t step = 0;
            if (prev_dp[s - 1] > best) {
                best = prev_dp[s - 1];
                step = 1;
            }
            if (can_skip[s] && prev_dp[s - 2] > best) {
                best = prev_dp[s - 2];
                step = 2;
            }
            if (best > kNegInf * 0.5f) {
                cur_dp[s] = best + emit(t, state_tok[s]);
                bp_t[s] = step;
            }
        }
        prev_dp.swap(cur_dp);
    }

    int32_t state = (prev_dp[S - 1] >= prev_dp[S - 2]) ? (S - 1) : (S - 2);
    if (prev_dp[state] <= kNegInf * 0.5f) return 0;

    std::vector<int32_t> path(static_cast<size_t>(num_frames));
    for (int32_t t = num_frames - 1; t >= 0; --t) {
        path[t] = state;
        if (t > 0) {
            state -= backptr[static_cast<size_t>(t) * S + state];
        }
    }

    std::vector<float> llr_sum(static_cast<size_t>(num_tokens), 0.0f);
    std::vector<int32_t> llr_cnt(static_cast<size_t>(num_tokens), 0);
    for (int32_t i = 0; i < num_tokens; ++i) {
        out_start_frame[i] = -1;
        out_end_frame[i] = -1;
    }

    for (int32_t t = 0; t < num_frames; ++t) {
        const int32_t s = path[t];
        if ((s & 1) == 1) {
            const int32_t tok_idx = (s - 1) / 2;
            if (out_start_frame[tok_idx] < 0) out_start_frame[tok_idx] = t;
            out_end_frame[tok_idx] = t + 1;
            if (out_llr != nullptr) {
                const float lp = emit(t, tokens[tok_idx]);
                const float mx = frame_max(t);
                llr_sum[tok_idx] += (lp - mx);
                llr_cnt[tok_idx] += 1;
            }
        }
    }

    if (out_llr != nullptr) {
        for (int32_t i = 0; i < num_tokens; ++i) {
            out_llr[i] = (llr_cnt[i] > 0) ? (llr_sum[i] / static_cast<float>(llr_cnt[i])) : -10.0f;
        }
    }
    return 1;
}

bool validate_ctc_args(
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    const int32_t* out_start_frame,
    const int32_t* out_end_frame) {
    if (num_frames <= 0 || vocab_size <= 0 || num_tokens <= 0 ||
        tokens == nullptr || out_start_frame == nullptr || out_end_frame == nullptr ||
        blank_id < 0 || blank_id >= vocab_size) {
        return false;
    }
    if (num_tokens > (std::numeric_limits<int32_t>::max() - 1) / 2) {
        return false;
    }
    const int64_t states = static_cast<int64_t>(num_tokens) * 2 + 1;
    // Guard against absurd lattice allocations (> 256 MB backpointer table).
    if (static_cast<int64_t>(num_frames) > (256LL * 1024 * 1024) / states) {
        return false;
    }
    return true;
}

}  // namespace

int32_t ctc_force_align_fp32(
    const float* log_probs,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr) {
    if (log_probs == nullptr ||
        !validate_ctc_args(num_frames, vocab_size, tokens, num_tokens, blank_id, out_start_frame, out_end_frame)) {
        return -1;
    }
    std::vector<float> max_cache;
    if (out_llr != nullptr) {
        max_cache.resize(static_cast<size_t>(num_frames));
    }
    for (int32_t t = 0; t < num_frames; ++t) {
        const float* row = log_probs + static_cast<size_t>(t) * vocab_size;
        if (!std::isfinite(row[0])) return -1;
        float mx = row[0];
        for (int32_t v = 1; v < vocab_size; ++v) {
            if (!std::isfinite(row[v])) return -1;
            if (row[v] > mx) mx = row[v];
        }
        if (out_llr != nullptr) {
            max_cache[t] = mx;
        }
    }
    return ctc_force_align_impl(
        [&](int32_t t, int32_t tok) { return log_probs[static_cast<size_t>(t) * vocab_size + tok]; },
        [&](int32_t t) { return max_cache[t]; },
        num_frames, vocab_size, tokens, num_tokens, blank_id, out_start_frame, out_end_frame, out_llr);
}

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
    float* out_llr) {
    if (neg_log_probs_u8 == nullptr || !(quant_scale > 0.0f) || !std::isfinite(quant_scale) ||
        !validate_ctc_args(num_frames, vocab_size, tokens, num_tokens, blank_id, out_start_frame, out_end_frame)) {
        return -1;
    }
    const float inv_scale = -1.0f / quant_scale;
    std::vector<float> max_cache;
    if (out_llr != nullptr) {
        max_cache.resize(static_cast<size_t>(num_frames));
        for (int32_t t = 0; t < num_frames; ++t) {
            const uint8_t* row = neg_log_probs_u8 + static_cast<size_t>(t) * vocab_size;
            uint8_t min_q = row[0];
            for (int32_t v = 1; v < vocab_size; ++v) {
                if (row[v] < min_q) min_q = row[v];
            }
            max_cache[t] = static_cast<float>(min_q) * inv_scale;
        }
    }
    return ctc_force_align_impl(
        [&](int32_t t, int32_t tok) {
            return static_cast<float>(neg_log_probs_u8[static_cast<size_t>(t) * vocab_size + tok]) * inv_scale;
        },
        [&](int32_t t) { return max_cache[t]; },
        num_frames, vocab_size, tokens, num_tokens, blank_id, out_start_frame, out_end_frame, out_llr);
}

}  // namespace verdandi
