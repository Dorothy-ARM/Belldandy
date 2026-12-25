#ifndef VERDANDI_ZIPFORMER2_H_
#define VERDANDI_ZIPFORMER2_H_

#include <cstdint>
#include <string>
#include <vector>

#include "pack.h"

namespace verdandi {

constexpr int32_t kNumStages = 6;
constexpr int32_t kLayersPerStage = 2;
constexpr int32_t kPosDim = 48;
constexpr int32_t kQueryHeadDim = 32;
constexpr int32_t kPosHeadDim = 4;
constexpr int32_t kValueHeadDim = 12;

struct LinearWeights {
    const TensorView* w = nullptr;
    const TensorView* b = nullptr;
};

struct Conv1dWeights {
    const TensorView* w = nullptr;
    const TensorView* b = nullptr;
};

struct Conv2dWeights {
    const TensorView* w = nullptr;
    const TensorView* b = nullptr;
};

struct BiasNormWeights {
    const TensorView* b = nullptr;
    float scale = 1.0f;  // precomputed exp(log_scale)
};

struct FeedForwardWeights {
    LinearWeights in_proj;
    LinearWeights out_proj;
    int32_t hidden_dim = 0;
};

struct NonlinAttnWeights {
    LinearWeights in_proj;
    LinearWeights out_proj;
    int32_t hidden_dim = 0;
};

struct SelfAttnWeights {
    LinearWeights in_proj;
    LinearWeights out_proj;
};

struct ConvModuleWeights {
    LinearWeights in_proj;
    Conv1dWeights dw;
    std::vector<float> dw_w_kd;  // Pre-transposed [K, D] for contiguous SIMD across channels
    LinearWeights out_proj;
    int32_t kernel = 0;
};

struct LayerWeights {
    LinearWeights aw_in;
    LinearWeights aw_pos;
    FeedForwardWeights ff1;
    FeedForwardWeights ff2;
    FeedForwardWeights ff3;
    NonlinAttnWeights nla;
    SelfAttnWeights sa1;
    SelfAttnWeights sa2;
    ConvModuleWeights cm1;
    ConvModuleWeights cm2;
    const float* bypass_mid_scale = nullptr;
    BiasNormWeights norm;
    const float* bypass_scale = nullptr;
};

struct StageWeights {
    int32_t dim = 0;
    int32_t ds = 1;
    int32_t heads = 4;
    int32_t kernel = 31;
    const float* ds_w = nullptr;          // [ds], null for stage 0
    const float* out_comb_scale = nullptr; // [dim], null for stage 0
    LayerWeights layers[kLayersPerStage];
};

struct DynamicQ8Matrix {
    int32_t out_dim = 0;
    int32_t in_dim = 0;
    std::vector<int8_t> q;
    std::vector<float> scales;
    bool valid() const { return !q.empty(); }
};

struct EmbedWeights {
    Conv2dWeights conv0;
    Conv2dWeights conv4;
    Conv2dWeights conv7;
    std::vector<float> conv7_w_hwic;  // [128, 3*3*32] channel-last im2col layout
    DynamicQ8Matrix conv7_q8;
    Conv2dWeights cn_dw;
    std::vector<float> cn_dw_w_hwc;   // [49, 128] channel-last depthwise layout
    Conv2dWeights cn_pw1;
    DynamicQ8Matrix cn_pw1_q8;
    Conv2dWeights cn_pw2;
    DynamicQ8Matrix cn_pw2_q8;
    LinearWeights out;
    BiasNormWeights out_norm;
};

struct ZipformerWorkspace {
    std::vector<float> buf_fbank;
    std::vector<float> buf_a;
    std::vector<float> buf_b;
    std::vector<float> buf_c;
    std::vector<float> buf_d;
    std::vector<float> buf_stage_orig;
    std::vector<float> buf_stage4;
    std::vector<float> buf_layer_orig;
    std::vector<float> buf_pe;
    std::vector<float> buf_aw_proj;
    std::vector<float> buf_aw_pos;
    std::vector<float> buf_attn;
    std::vector<float> buf_tmp1;
    std::vector<float> buf_tmp2;
    std::vector<float> buf_tmp3;
    std::vector<int8_t> xq_buf;
    std::vector<float> xs_buf;

    // Pre-reserve exact capacities for standard padded segments (15s + 0.75s pad -> 1600 fbank frames)
    // to prevent libc++ std::vector 2x geometric doubling from inflating pooled worker RAM.
    void reserve_default() {
        constexpr size_t kDefaultFbank = 1600;
        constexpr size_t kDefaultT = (kDefaultFbank - 7) / 2;  // 796
        buf_fbank.reserve(kDefaultFbank * 80);
        buf_a.reserve(kDefaultT * 19 * 128);
        buf_attn.reserve(4 * kDefaultT * kDefaultT);
    }

    size_t reserved_bytes() const {
        const size_t floats =
            buf_fbank.capacity() + buf_a.capacity() + buf_b.capacity() + buf_c.capacity() +
            buf_d.capacity() + buf_stage_orig.capacity() + buf_stage4.capacity() +
            buf_layer_orig.capacity() + buf_pe.capacity() + buf_aw_proj.capacity() +
            buf_aw_pos.capacity() + buf_attn.capacity() + buf_tmp1.capacity() +
            buf_tmp2.capacity() + buf_tmp3.capacity() + xs_buf.capacity();
        return floats * sizeof(float) + xq_buf.capacity() * sizeof(int8_t);
    }
};

class Zipformer2Model {
public:
    bool init(const PackFile& pack, std::string& error_out);

    int32_t vocab_size() const { return vocab_size_; }

    static int32_t output_frames(int32_t num_fbank_frames) {
        if (num_fbank_frames < 9) return 0;
        return (num_fbank_frames - 7) / 2;
    }

    /**
     * Runs encoder + CTC LogSoftmax on `[num_frames, 80]` Fbank features.
     * Writes `[t_out, vocab_size]` log-probabilities into `out_log_probs`.
     */
    int32_t forward(
        const float* fbank,
        int32_t num_frames,
        float* out_log_probs,
        int32_t max_out_frames,
        ZipformerWorkspace& ws) const;

private:
    EmbedWeights embed_;
    StageWeights stages_[kNumStages];
    LinearWeights ctc_;
    int32_t vocab_size_ = 31;
};

}  // namespace verdandi

#endif  // VERDANDI_ZIPFORMER2_H_
