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

struct EmbedWeights {
    Conv2dWeights conv0;
    Conv2dWeights conv4;
    Conv2dWeights conv7;
    Conv2dWeights cn_dw;
    Conv2dWeights cn_pw1;
    Conv2dWeights cn_pw2;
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
