#include "zipformer2.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>

#include "kernels/fast_math.h"
#include "kernels/gemm.h"

namespace verdandi {

namespace {

constexpr int32_t kStageDims[kNumStages] = {128, 192, 192, 192, 192, 128};
constexpr int32_t kStageDs[kNumStages] = {1, 2, 4, 8, 4, 2};
constexpr int32_t kStageHeads[kNumStages] = {4, 4, 4, 8, 4, 4};
constexpr int32_t kStageKernels[kNumStages] = {31, 31, 15, 15, 15, 31};
constexpr double kPi = 3.14159265358979323846;

template <typename T>
inline void tight_resize(std::vector<T>& vec, size_t n) {
    if (vec.capacity() < n) vec.reserve(n);
    vec.resize(n);
}

DynamicQ8Matrix quantize_matrix_q8(const float* W, int32_t rows, int32_t cols) {
    DynamicQ8Matrix m;
    m.out_dim = rows;
    m.in_dim = cols;
    m.q.resize(static_cast<size_t>(rows) * cols);
    m.scales.resize(static_cast<size_t>(rows));
    for (int32_t r = 0; r < rows; ++r) {
        const float* row = W + static_cast<size_t>(r) * cols;
        float max_abs = 0.0f;
        for (int32_t c = 0; c < cols; ++c) {
            float a = std::fabs(row[c]);
            if (a > max_abs) max_abs = a;
        }
        const float scale = (max_abs > 0.0f) ? (max_abs / 127.0f) : 1.0f;
        const float inv = (max_abs > 0.0f) ? (127.0f / max_abs) : 0.0f;
        m.scales[r] = scale;
        int8_t* dst = m.q.data() + static_cast<size_t>(r) * cols;
        for (int32_t c = 0; c < cols; ++c) {
            int32_t qv = static_cast<int32_t>(std::lrintf(row[c] * inv));
            if (qv > 127) qv = 127;
            else if (qv < -127) qv = -127;
            dst[c] = static_cast<int8_t>(qv);
        }
    }
    return m;
}

void apply_linear_q8_mat(
    const DynamicQ8Matrix& qm,
    const float* bias,
    const float* X,
    int32_t M,
    float* Y,
    ZipformerWorkspace& ws) {
    const size_t xq_need = static_cast<size_t>(M) * qm.in_dim;
    if (ws.xq_buf.size() < xq_need) ws.xq_buf.resize(xq_need);
    if (ws.xs_buf.size() < static_cast<size_t>(M)) ws.xs_buf.resize(static_cast<size_t>(M));
    linear_q8(X, M, qm.in_dim, qm.q.data(), qm.scales.data(), bias, Y, qm.out_dim, ws.xq_buf.data(), ws.xs_buf.data());
}

void apply_linear(
    const LinearWeights& lw,
    const float* X,
    int32_t M,
    float* Y,
    ZipformerWorkspace& ws) {
    const TensorView& W = *lw.w;
    const int32_t N = static_cast<int32_t>(W.dims[0]);
    const int32_t K = static_cast<int32_t>(W.dims[1]);
    const float* bias = lw.b ? lw.b->fp32() : nullptr;
    if (W.is_q8()) {
        const size_t xq_need = static_cast<size_t>(M) * K;
        if (ws.xq_buf.size() < xq_need) ws.xq_buf.resize(xq_need);
        if (ws.xs_buf.size() < static_cast<size_t>(M)) ws.xs_buf.resize(static_cast<size_t>(M));
        linear_q8(X, M, K, W.q8_weights(), W.q8_scales(), bias, Y, N, ws.xq_buf.data(), ws.xs_buf.data());
    } else {
        linear_fp32(X, M, K, W.fp32(), bias, Y, N);
    }
}

void apply_bias_norm_inplace(float* X, int32_t T, int32_t D, const BiasNormWeights& bn) {
    const float* b = bn.b->fp32();
    const float scale = bn.scale;
    const float inv_d = 1.0f / static_cast<float>(D);
    for (int32_t t = 0; t < T; ++t) {
        float* row = X + static_cast<size_t>(t) * D;
        float sum_sq = 0.0f;
        for (int32_t d = 0; d < D; ++d) {
            float diff = row[d] - b[d];
            sum_sq += diff * diff;
        }
        float rms_inv = scale / std::sqrt(std::max(sum_sq * inv_d, 1e-12f));
        for (int32_t d = 0; d < D; ++d) {
            row[d] *= rms_inv;
        }
    }
}

void apply_bypass_inplace(float* cur, const float* orig, const float* scale, int32_t T, int32_t D) {
    for (int32_t t = 0; t < T; ++t) {
        float* c = cur + static_cast<size_t>(t) * D;
        const float* o = orig + static_cast<size_t>(t) * D;
        for (int32_t d = 0; d < D; ++d) {
            c[d] = o[d] + (c[d] - o[d]) * scale[d];
        }
    }
}

void add_inplace(float* dst, const float* src, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        dst[i] += src[i];
    }
}

// 2D convolution on NCHW layout: in [Cin, Hin, Win] -> out [Cout, Hout, Wout]
void conv2d_nchw(
    const float* in,
    int32_t cin,
    int32_t hin,
    int32_t win,
    const Conv2dWeights& cw,
    int32_t stride_h,
    int32_t stride_w,
    int32_t pad_h,
    int32_t pad_w,
    int32_t groups,
    int32_t act_mode,  // 0=none, 1=SwooshR, 2=SwooshL
    float* out,
    int32_t& hout,
    int32_t& wout) {
    const int32_t cout = static_cast<int32_t>(cw.w->dims[0]);
    const int32_t cin_per_g = static_cast<int32_t>(cw.w->dims[1]);
    const int32_t kh = static_cast<int32_t>(cw.w->dims[2]);
    const int32_t kw = static_cast<int32_t>(cw.w->dims[3]);
    hout = (hin + 2 * pad_h - kh) / stride_h + 1;
    wout = (win + 2 * pad_w - kw) / stride_w + 1;
    const float* W = cw.w->fp32();
    const float* B = cw.b->fp32();
    const int32_t cout_per_g = cout / groups;

    for (int32_t oc = 0; oc < cout; ++oc) {
        const int32_t g = oc / cout_per_g;
        const int32_t ic_base = g * cin_per_g;
        const float bias = B[oc];
        const float* w_oc = W + static_cast<size_t>(oc) * cin_per_g * kh * kw;
        float* out_oc = out + static_cast<size_t>(oc) * hout * wout;

        for (int32_t oh = 0; oh < hout; ++oh) {
            const int32_t ih0 = oh * stride_h - pad_h;
            for (int32_t ow = 0; ow < wout; ++ow) {
                const int32_t iw0 = ow * stride_w - pad_w;
                float acc = bias;
                for (int32_t ic = 0; ic < cin_per_g; ++ic) {
                    const float* in_c = in + static_cast<size_t>(ic_base + ic) * hin * win;
                    const float* w_ic = w_oc + static_cast<size_t>(ic) * kh * kw;
                    for (int32_t fh = 0; fh < kh; ++fh) {
                        const int32_t ih = ih0 + fh;
                        if (ih < 0 || ih >= hin) continue;
                        const float* in_row = in_c + static_cast<size_t>(ih) * win;
                        const float* w_row = w_ic + static_cast<size_t>(fh) * kw;
                        for (int32_t fw = 0; fw < kw; ++fw) {
                            const int32_t iw = iw0 + fw;
                            if (iw < 0 || iw >= win) continue;
                            acc += in_row[iw] * w_row[fw];
                        }
                    }
                }
                out_oc[static_cast<size_t>(oh) * wout + ow] = acc;
            }
        }
    }
    const size_t total = static_cast<size_t>(cout) * hout * wout;
    if (act_mode == 1) swoosh_r_inplace(out, total);
    else if (act_mode == 2) swoosh_l_inplace(out, total);
    (void)cin;
}

void compute_compact_rel_pe(int32_t T, std::vector<float>& pe_out) {
    const int32_t L = 2 * T - 1;
    pe_out.resize(static_cast<size_t>(L) * kPosDim);
    const double comp = std::sqrt(static_cast<double>(kPosDim));
    const double length_scale = static_cast<double>(kPosDim) / (2.0 * kPi);
    const int32_t half = T - 1;

    for (int32_t row = 0; row < L; ++row) {
        const double x = static_cast<double>(row - half);
        const double sign_x = (x > 0.0) ? 1.0 : ((x < 0.0) ? -1.0 : 0.0);
        const double x_comp = comp * sign_x * std::log1p(std::fabs(x) / comp);
        const double x_atan = std::atan(x_comp / length_scale);
        float* dst = pe_out.data() + static_cast<size_t>(row) * kPosDim;
        for (int32_t k = 0; k < kPosDim / 2; ++k) {
            const double ang = static_cast<double>(k + 1) * x_atan;
            dst[2 * k] = static_cast<float>(std::cos(ang));
            dst[2 * k + 1] = static_cast<float>(std::sin(ang));
        }
        dst[kPosDim - 1] = 1.0f;
    }
}

void compute_rel_pos_attn_weights(
    const float* X,
    const float* pe,
    int32_t T,
    int32_t H,
    const LayerWeights& lw,
    ZipformerWorkspace& ws) {
    const int32_t proj_dim = H * (2 * kQueryHeadDim + kPosHeadDim);
    ws.buf_aw_proj.resize(static_cast<size_t>(T) * proj_dim);
    apply_linear(lw.aw_in, X, T, ws.buf_aw_proj.data(), ws);

    const int32_t L = 2 * T - 1;
    const int32_t p_dim = H * kPosHeadDim;
    ws.buf_aw_pos.resize(static_cast<size_t>(L) * p_dim);
    apply_linear(lw.aw_pos, pe, L, ws.buf_aw_pos.data(), ws);

    tight_resize(ws.buf_attn, static_cast<size_t>(H) * T * T);

    const int32_t k_off = H * kQueryHeadDim;
    const int32_t pos_off = 2 * H * kQueryHeadDim;

    // Pack per-head Q [T, 32] and K [T, 32] contiguously so Q @ K^T uses tiled SIMD linear_fp32!
    ws.buf_tmp1.resize(static_cast<size_t>(T) * kQueryHeadDim);  // Q_h
    ws.buf_tmp2.resize(static_cast<size_t>(T) * kQueryHeadDim);  // K_h
    ws.buf_tmp3.resize(static_cast<size_t>(L) * kPosHeadDim);    // P_h

    for (int32_t h = 0; h < H; ++h) {
        for (int32_t t = 0; t < T; ++t) {
            const float* proj_t = ws.buf_aw_proj.data() + static_cast<size_t>(t) * proj_dim;
            std::memcpy(ws.buf_tmp1.data() + static_cast<size_t>(t) * kQueryHeadDim,
                        proj_t + h * kQueryHeadDim, kQueryHeadDim * sizeof(float));
            std::memcpy(ws.buf_tmp2.data() + static_cast<size_t>(t) * kQueryHeadDim,
                        proj_t + k_off + h * kQueryHeadDim, kQueryHeadDim * sizeof(float));
        }
        for (int32_t r = 0; r < L; ++r) {
            const float* p_r = ws.buf_aw_pos.data() + static_cast<size_t>(r) * p_dim + h * kPosHeadDim;
            float* dst = ws.buf_tmp3.data() + static_cast<size_t>(r) * kPosHeadDim;
            dst[0] = p_r[0]; dst[1] = p_r[1]; dst[2] = p_r[2]; dst[3] = p_r[3];
        }

        float* attn_h = ws.buf_attn.data() + static_cast<size_t>(h) * T * T;
        linear_fp32(ws.buf_tmp1.data(), T, kQueryHeadDim, ws.buf_tmp2.data(), nullptr, attn_h, T);

        for (int32_t i = 0; i < T; ++i) {
            const float* pos_ih = ws.buf_aw_proj.data() + static_cast<size_t>(i) * proj_dim + pos_off + h * kPosHeadDim;
            const float p0 = pos_ih[0], p1 = pos_ih[1], p2 = pos_ih[2], p3 = pos_ih[3];
            float* row = attn_h + static_cast<size_t>(i) * T;
            const float* p_base = ws.buf_tmp3.data() + static_cast<size_t>(T - 1 - i) * kPosHeadDim;

            for (int32_t j = 0; j < T; ++j) {
                const float* p_j = p_base + static_cast<size_t>(j) * kPosHeadDim;
                row[j] += (p0 * p_j[0] + p1 * p_j[1] + p2 * p_j[2] + p3 * p_j[3]);
            }
            softmax_row_inplace(row, T);
        }
    }
}

void run_feed_forward(
    float* X,
    int32_t T,
    int32_t D,
    const FeedForwardWeights& ff,
    ZipformerWorkspace& ws) {
    const int32_t H = ff.hidden_dim;
    ws.buf_tmp1.resize(static_cast<size_t>(T) * H);
    apply_linear(ff.in_proj, X, T, ws.buf_tmp1.data(), ws);
    swoosh_l_inplace(ws.buf_tmp1.data(), static_cast<size_t>(T) * H);
    ws.buf_tmp2.resize(static_cast<size_t>(T) * D);
    apply_linear(ff.out_proj, ws.buf_tmp1.data(), T, ws.buf_tmp2.data(), ws);
    add_inplace(X, ws.buf_tmp2.data(), static_cast<size_t>(T) * D);
}

void run_nonlin_attention(
    float* X,
    const float* attn_head0,
    int32_t T,
    int32_t D,
    const NonlinAttnWeights& nla,
    ZipformerWorkspace& ws) {
    const int32_t nh = nla.hidden_dim;
    ws.buf_tmp1.resize(static_cast<size_t>(T) * (3 * nh));
    apply_linear(nla.in_proj, X, T, ws.buf_tmp1.data(), ws);

    // Compute vt[t, c] = v[t, c] * tanh(s[t, c]) vectorized, then transpose into vt_T[nh, T].
    ws.buf_tmp2.resize(static_cast<size_t>(nh) * T);
    for (int32_t t = 0; t < T; ++t) {
        const float* row = ws.buf_tmp1.data() + static_cast<size_t>(t) * (3 * nh);
        const float* s = row;
        const float* v = row + nh;
        int32_t c = 0;
#if defined(__aarch64__)
        for (; c + 4 <= nh; c += 4) {
            float32x4_t vt = vmulq_f32(vld1q_f32(v + c), vtanhq_f32_fast(vld1q_f32(s + c)));
            ws.buf_tmp2[static_cast<size_t>(c + 0) * T + t] = vgetq_lane_f32(vt, 0);
            ws.buf_tmp2[static_cast<size_t>(c + 1) * T + t] = vgetq_lane_f32(vt, 1);
            ws.buf_tmp2[static_cast<size_t>(c + 2) * T + t] = vgetq_lane_f32(vt, 2);
            ws.buf_tmp2[static_cast<size_t>(c + 3) * T + t] = vgetq_lane_f32(vt, 3);
        }
#endif
        for (; c < nh; ++c) {
            ws.buf_tmp2[static_cast<size_t>(c) * T + t] = v[c] * std::tanh(s[c]);
        }
    }

    ws.buf_tmp3.resize(static_cast<size_t>(T) * nh);
    linear_fp32(attn_head0, T, T, ws.buf_tmp2.data(), nullptr, ws.buf_tmp3.data(), nh);

    for (int32_t i = 0; i < T; ++i) {
        const float* y_row = ws.buf_tmp1.data() + static_cast<size_t>(i) * (3 * nh) + 2 * nh;
        float* out_row = ws.buf_tmp3.data() + static_cast<size_t>(i) * nh;
        for (int32_t c = 0; c < nh; ++c) {
            out_row[c] *= y_row[c];
        }
    }

    ws.buf_tmp2.resize(static_cast<size_t>(T) * D);
    apply_linear(nla.out_proj, ws.buf_tmp3.data(), T, ws.buf_tmp2.data(), ws);
    add_inplace(X, ws.buf_tmp2.data(), static_cast<size_t>(T) * D);
}

void run_self_attention(
    float* X,
    const float* attn,
    int32_t T,
    int32_t D,
    int32_t H,
    const SelfAttnWeights& sa,
    ZipformerWorkspace& ws) {
    const int32_t v_dim = H * kValueHeadDim;
    ws.buf_tmp1.resize(static_cast<size_t>(T) * v_dim);
    apply_linear(sa.in_proj, X, T, ws.buf_tmp1.data(), ws);

    ws.buf_tmp2.resize(static_cast<size_t>(T) * v_dim);
    ws.buf_tmp3.resize(static_cast<size_t>(kValueHeadDim) * T + static_cast<size_t>(T) * kValueHeadDim);
    float* v_t = ws.buf_tmp3.data();
    float* ctx_h = ws.buf_tmp3.data() + static_cast<size_t>(kValueHeadDim) * T;

    for (int32_t h = 0; h < H; ++h) {
        const float* attn_h = attn + static_cast<size_t>(h) * T * T;
        const int32_t h_off = h * kValueHeadDim;
        for (int32_t t = 0; t < T; ++t) {
            const float* v_th = ws.buf_tmp1.data() + static_cast<size_t>(t) * v_dim + h_off;
            for (int32_t c = 0; c < kValueHeadDim; ++c) {
                v_t[static_cast<size_t>(c) * T + t] = v_th[c];
            }
        }
        linear_fp32(attn_h, T, T, v_t, nullptr, ctx_h, kValueHeadDim);
        for (int32_t t = 0; t < T; ++t) {
            std::memcpy(
                ws.buf_tmp2.data() + static_cast<size_t>(t) * v_dim + h_off,
                ctx_h + static_cast<size_t>(t) * kValueHeadDim,
                kValueHeadDim * sizeof(float));
        }
    }

    ws.buf_tmp3.resize(static_cast<size_t>(T) * D);
    apply_linear(sa.out_proj, ws.buf_tmp2.data(), T, ws.buf_tmp3.data(), ws);
    add_inplace(X, ws.buf_tmp3.data(), static_cast<size_t>(T) * D);
}

void run_conv_module(
    float* X,
    int32_t T,
    int32_t D,
    const ConvModuleWeights& cm,
    ZipformerWorkspace& ws) {
    ws.buf_tmp1.resize(static_cast<size_t>(T) * (2 * D));
    apply_linear(cm.in_proj, X, T, ws.buf_tmp1.data(), ws);

    // GLU: y[t, c] = a[t, c] * sigmoid(b[t, c]), stored in [T, D]
    ws.buf_tmp2.resize(static_cast<size_t>(T) * D);
    for (int32_t t = 0; t < T; ++t) {
        const float* row = ws.buf_tmp1.data() + static_cast<size_t>(t) * (2 * D);
        float* dst = ws.buf_tmp2.data() + static_cast<size_t>(t) * D;
        glu_sigmoid_row(row, dst, D);
    }

    // Depthwise 1D conv (symmetric zero-padding pad = K/2) using pre-transposed dw_w_kd[K, D]
    const int32_t K = cm.kernel;
    const int32_t pad = K / 2;
    const float* dw_w_kd = cm.dw_w_kd.data();  // [K, D] contiguous across channels
    const float* dw_b = cm.dw.b->fp32();       // [D]
    ws.buf_tmp3.resize(static_cast<size_t>(T) * D);

    for (int32_t t = 0; t < T; ++t) {
        float* out_t = ws.buf_tmp3.data() + static_cast<size_t>(t) * D;
        std::memcpy(out_t, dw_b, static_cast<size_t>(D) * sizeof(float));
        const int32_t k_start = std::max(0, pad - t);
        const int32_t k_end = std::min(K, T - t + pad);
        for (int32_t k = k_start; k < k_end; ++k) {
            const float* __restrict__ in_tk = ws.buf_tmp2.data() + static_cast<size_t>(t + k - pad) * D;
            const float* __restrict__ wk = dw_w_kd + static_cast<size_t>(k) * D;
            float* __restrict__ dst_t = out_t;
            for (int32_t c = 0; c < D; ++c) {
                dst_t[c] += in_tk[c] * wk[c];
            }
        }
    }
    swoosh_r_inplace(ws.buf_tmp3.data(), static_cast<size_t>(T) * D);

    ws.buf_tmp2.resize(static_cast<size_t>(T) * D);
    apply_linear(cm.out_proj, ws.buf_tmp3.data(), T, ws.buf_tmp2.data(), ws);
    add_inplace(X, ws.buf_tmp2.data(), static_cast<size_t>(T) * D);
}

void run_layer(
    float* X,
    const float* pe,
    int32_t T,
    int32_t D,
    int32_t H,
    const LayerWeights& lw,
    ZipformerWorkspace& ws) {
    const size_t n = static_cast<size_t>(T) * D;
    ws.buf_layer_orig.resize(n);
    std::memcpy(ws.buf_layer_orig.data(), X, n * sizeof(float));

    compute_rel_pos_attn_weights(X, pe, T, H, lw, ws);
    run_feed_forward(X, T, D, lw.ff1, ws);
    run_nonlin_attention(X, ws.buf_attn.data(), T, D, lw.nla, ws);
    run_self_attention(X, ws.buf_attn.data(), T, D, H, lw.sa1, ws);
    run_conv_module(X, T, D, lw.cm1, ws);
    run_feed_forward(X, T, D, lw.ff2, ws);
    apply_bypass_inplace(X, ws.buf_layer_orig.data(), lw.bypass_mid_scale, T, D);
    run_self_attention(X, ws.buf_attn.data(), T, D, H, lw.sa2, ws);
    run_conv_module(X, T, D, lw.cm2, ws);
    run_feed_forward(X, T, D, lw.ff3, ws);
    apply_bias_norm_inplace(X, T, D, lw.norm);
    apply_bypass_inplace(X, ws.buf_layer_orig.data(), lw.bypass_scale, T, D);
}

void simple_downsample(
    const float* in,
    int32_t T,
    int32_t D,
    int32_t ds,
    const float* ds_w,
    float* out,
    int32_t& T_ds) {
    T_ds = (T + ds - 1) / ds;
    for (int32_t i = 0; i < T_ds; ++i) {
        float* dst = out + static_cast<size_t>(i) * D;
        std::memset(dst, 0, static_cast<size_t>(D) * sizeof(float));
        for (int32_t k = 0; k < ds; ++k) {
            const int32_t src_t = std::min(i * ds + k, T - 1);
            const float w = ds_w[k];
            const float* src = in + static_cast<size_t>(src_t) * D;
            for (int32_t d = 0; d < D; ++d) {
                dst[d] += src[d] * w;
            }
        }
    }
}

void simple_upsample(
    const float* in,
    int32_t T_ds,
    int32_t T_orig,
    int32_t D,
    int32_t ds,
    float* out) {
    for (int32_t t = 0; t < T_orig; ++t) {
        const int32_t src_i = std::min(t / ds, T_ds - 1);
        std::memcpy(
            out + static_cast<size_t>(t) * D,
            in + static_cast<size_t>(src_i) * D,
            static_cast<size_t>(D) * sizeof(float));
    }
}

}  // namespace

bool Zipformer2Model::init(const PackFile& pack, std::string& error_out) {
    try {
        auto require_shape = [&](const TensorView& tv, const std::string& name, std::initializer_list<uint32_t> expected, bool allow_q8) {
            if (!allow_q8 && !tv.is_fp32()) {
                throw std::runtime_error("Expected FP32 tensor for " + name);
            }
            if (allow_q8 && !tv.is_fp32() && !tv.is_q8()) {
                throw std::runtime_error("Unsupported dtype for " + name);
            }
            if (tv.ndim != expected.size()) {
                throw std::runtime_error("Unexpected rank for " + name);
            }
            uint32_t idx = 0;
            for (uint32_t d : expected) {
                if (tv.dims[idx++] != d) {
                    throw std::runtime_error("Unexpected shape for " + name);
                }
            }
        };
        auto get_lin = [&](const std::string& p, uint32_t out_d, uint32_t in_d, bool has_bias = true) -> LinearWeights {
            LinearWeights lw;
            lw.w = &pack.require(p + ".w");
            require_shape(*lw.w, p + ".w", {out_d, in_d}, true);
            if (has_bias) {
                lw.b = &pack.require(p + ".b");
                require_shape(*lw.b, p + ".b", {out_d}, false);
            }
            return lw;
        };
        auto get_c2d = [&](const std::string& p, uint32_t co, uint32_t ci, uint32_t kh, uint32_t kw) -> Conv2dWeights {
            const TensorView& w = pack.require(p + ".w");
            const TensorView& b = pack.require(p + ".b");
            require_shape(w, p + ".w", {co, ci, kh, kw}, false);
            require_shape(b, p + ".b", {co}, false);
            return Conv2dWeights{&w, &b};
        };
        auto get_bn = [&](const std::string& p, uint32_t dim) -> BiasNormWeights {
            BiasNormWeights bn;
            bn.b = &pack.require(p + ".b");
            require_shape(*bn.b, p + ".b", {dim}, false);
            const TensorView& ls = pack.require(p + ".log_scale");
            require_shape(ls, p + ".log_scale", {1}, false);
            bn.scale = std::exp(ls.fp32()[0]);
            return bn;
        };

        embed_.conv0 = get_c2d("embed.conv.0", 8, 1, 3, 3);
        embed_.conv4 = get_c2d("embed.conv.4", 32, 8, 3, 3);
        embed_.conv7 = get_c2d("embed.conv.7", 128, 32, 3, 3);
        embed_.cn_dw = get_c2d("embed.convnext.depthwise_conv", 128, 1, 7, 7);
        embed_.cn_pw1 = get_c2d("embed.convnext.pointwise_conv1", 384, 128, 1, 1);
        embed_.cn_pw2 = get_c2d("embed.convnext.pointwise_conv2", 128, 384, 1, 1);
        embed_.out = get_lin("embed.out", 128, 2432);
        embed_.out_norm = get_bn("embed.out_norm", 128);

        // Pre-transpose conv7 [128, 32, 3, 3] -> [128, 3, 3, 32] (channel-last im2col) and
        // cn_dw [128, 1, 7, 7] -> [49, 128] (channel-last SIMD depthwise conv).
        embed_.conv7_w_hwic.resize(128 * 9 * 32);
        {
            const float* src = embed_.conv7.w->fp32();
            for (int32_t oc = 0; oc < 128; ++oc) {
                for (int32_t ic = 0; ic < 32; ++ic) {
                    for (int32_t fh = 0; fh < 3; ++fh) {
                        for (int32_t fw = 0; fw < 3; ++fw) {
                            embed_.conv7_w_hwic[((oc * 3 + fh) * 3 + fw) * 32 + ic] =
                                src[((oc * 32 + ic) * 3 + fh) * 3 + fw];
                        }
                    }
                }
            }
        }
        embed_.cn_dw_w_hwc.resize(49 * 128);
        {
            const float* src = embed_.cn_dw.w->fp32();
            for (int32_t c = 0; c < 128; ++c) {
                for (int32_t tap = 0; tap < 49; ++tap) {
                    embed_.cn_dw_w_hwc[tap * 128 + c] = src[c * 49 + tap];
                }
            }
        }
        // For Q8 packs, pre-quantize heavy embed GEMMs (conv7, cn_pw1, cn_pw2 = ~1.9B MACs/15s)
        // once at model load so they execute on ARM64 I8MM/DotProd without changing the .pack format.
        if (pack.is_quantized()) {
            embed_.conv7_q8 = quantize_matrix_q8(embed_.conv7_w_hwic.data(), 128, 288);
            embed_.cn_pw1_q8 = quantize_matrix_q8(embed_.cn_pw1.w->fp32(), 384, 128);
            embed_.cn_pw2_q8 = quantize_matrix_q8(embed_.cn_pw2.w->fp32(), 128, 384);
        }

        for (int32_t s = 0; s < kNumStages; ++s) {
            StageWeights& st = stages_[s];
            st.dim = kStageDims[s];
            st.ds = kStageDs[s];
            st.heads = kStageHeads[s];
            st.kernel = kStageKernels[s];
            const uint32_t D = static_cast<uint32_t>(st.dim);
            const uint32_t H = static_cast<uint32_t>(st.heads);
            const uint32_t K = static_cast<uint32_t>(st.kernel);
            if (s > 0) {
                const TensorView& dsw = pack.require("s" + std::to_string(s) + ".ds.w");
                require_shape(dsw, "s" + std::to_string(s) + ".ds.w", {static_cast<uint32_t>(st.ds)}, false);
                st.ds_w = dsw.fp32();
                const TensorView& oc = pack.require("s" + std::to_string(s) + ".out_comb.scale");
                require_shape(oc, "s" + std::to_string(s) + ".out_comb.scale", {D}, false);
                st.out_comb_scale = oc.fp32();
            }
            for (int32_t l = 0; l < kLayersPerStage; ++l) {
                const std::string p = "s" + std::to_string(s) + ".l" + std::to_string(l) + ".";
                LayerWeights& lw = st.layers[l];
                lw.aw_in = get_lin(p + "aw.in", H * (2 * kQueryHeadDim + kPosHeadDim), D);
                lw.aw_pos = get_lin(p + "aw.pos", H * kPosHeadDim, kPosDim, false);

                lw.ff1.in_proj = get_lin(p + "ff1.in", 288, D);
                lw.ff1.out_proj = get_lin(p + "ff1.out", D, 288);
                lw.ff1.hidden_dim = 288;

                lw.ff2.in_proj = get_lin(p + "ff2.in", 384, D);
                lw.ff2.out_proj = get_lin(p + "ff2.out", D, 384);
                lw.ff2.hidden_dim = 384;

                lw.ff3.in_proj = get_lin(p + "ff3.in", 480, D);
                lw.ff3.out_proj = get_lin(p + "ff3.out", D, 480);
                lw.ff3.hidden_dim = 480;

                const uint32_t nh = (3 * D) / 4;
                lw.nla.in_proj = get_lin(p + "nla.in", 3 * nh, D);
                lw.nla.out_proj = get_lin(p + "nla.out", D, nh);
                lw.nla.hidden_dim = static_cast<int32_t>(nh);

                const uint32_t v_dim = H * kValueHeadDim;
                lw.sa1.in_proj = get_lin(p + "sa1.in", v_dim, D);
                lw.sa1.out_proj = get_lin(p + "sa1.out", D, v_dim);
                lw.sa2.in_proj = get_lin(p + "sa2.in", v_dim, D);
                lw.sa2.out_proj = get_lin(p + "sa2.out", D, v_dim);

                auto init_cm = [&](ConvModuleWeights& cm, const std::string& name) {
                    cm.in_proj = get_lin(p + name + ".in", 2 * D, D);
                    const TensorView& dww = pack.require(p + name + ".dw.w");
                    const TensorView& dwb = pack.require(p + name + ".dw.b");
                    require_shape(dww, p + name + ".dw.w", {D, 1, K}, false);
                    require_shape(dwb, p + name + ".dw.b", {D}, false);
                    cm.dw = {&dww, &dwb};
                    cm.out_proj = get_lin(p + name + ".out", D, D);
                    cm.kernel = st.kernel;
                    const float* src = dww.fp32();  // [D, 1, K]
                    cm.dw_w_kd.resize(static_cast<size_t>(st.kernel) * st.dim);
                    for (int32_t c = 0; c < st.dim; ++c) {
                        for (int32_t k = 0; k < st.kernel; ++k) {
                            cm.dw_w_kd[static_cast<size_t>(k) * st.dim + c] = src[static_cast<size_t>(c) * st.kernel + k];
                        }
                    }
                };
                init_cm(lw.cm1, "cm1");
                init_cm(lw.cm2, "cm2");

                const TensorView& bm = pack.require(p + "bypass_mid.scale");
                require_shape(bm, p + "bypass_mid.scale", {D}, false);
                lw.bypass_mid_scale = bm.fp32();
                lw.norm = get_bn(p + "norm", D);
                const TensorView& bp = pack.require(p + "bypass.scale");
                require_shape(bp, p + "bypass.scale", {D}, false);
                lw.bypass_scale = bp.fp32();
            }
        }

        const uint32_t vocab_u32 = static_cast<uint32_t>(pack.vocab().size());
        ctc_ = get_lin("ctc", vocab_u32, 192);
        vocab_size_ = static_cast<int32_t>(vocab_u32);
        return true;
    } catch (const std::exception& ex) {
        error_out = ex.what();
        return false;
    }
}

int32_t Zipformer2Model::forward(
    const float* fbank,
    int32_t num_frames,
    float* out_log_probs,
    int32_t max_out_frames,
    ZipformerWorkspace& ws) const {
    const int32_t T = output_frames(num_frames);
    if (T <= 0) return 0;
    if (out_log_probs == nullptr || max_out_frames < T) return -1;

    // 1. Encoder embed: SIMD-vectorized Conv2dSubsampling (im2col + GEMM) + channel-last ConvNeXt.
    // Reuses `ws.buf_attn` as ping-pong partner to `ws.buf_a` and tiles all embed GEMMs over 64-row
    // slices so peak workspace stays ~23 MiB per worker while running ~6-10x faster on ARM64.
    int32_t h0, w0;
    // conv0: [1, num_frames, 80] -> [8, h0=num_frames-2, 80] + SwooshR (NCHW)
    tight_resize(ws.buf_a, static_cast<size_t>(8) * (num_frames - 2) * 80);
    conv2d_nchw(fbank, 1, num_frames, 80, embed_.conv0, 1, 1, 0, 1, 1, 1, ws.buf_a.data(), h0, w0);

    // conv4: NCHW [8, h0, 80] -> channel-last [h1, 39, 32] via tiled im2col + 4x4 NEON linear_fp32
    constexpr int32_t kEmbedTile = 64;
    const int32_t h1 = (h0 - 3) / 2 + 1;
    tight_resize(ws.buf_attn, static_cast<size_t>(h1) * 39 * 32);
    ws.buf_tmp1.resize(static_cast<size_t>(kEmbedTile) * 39 * 72);
    for (int32_t oh0 = 0; oh0 < h1; oh0 += kEmbedTile) {
        const int32_t tile_h = std::min(kEmbedTile, h1 - oh0);
        const int32_t rows = tile_h * 39;
        for (int32_t dh = 0; dh < tile_h; ++dh) {
            const int32_t ih0 = (oh0 + dh) * 2;
            for (int32_t ow = 0; ow < 39; ++ow) {
                const int32_t iw0 = ow * 2;
                float* col = ws.buf_tmp1.data() + static_cast<size_t>(dh * 39 + ow) * 72;
                for (int32_t ic = 0; ic < 8; ++ic) {
                    const float* in_c = ws.buf_a.data() + static_cast<size_t>(ic) * h0 * 80;
                    float* dst_c = col + ic * 9;
                    const float* r0 = in_c + static_cast<size_t>(ih0 + 0) * 80 + iw0;
                    const float* r1 = in_c + static_cast<size_t>(ih0 + 1) * 80 + iw0;
                    const float* r2 = in_c + static_cast<size_t>(ih0 + 2) * 80 + iw0;
                    dst_c[0] = r0[0]; dst_c[1] = r0[1]; dst_c[2] = r0[2];
                    dst_c[3] = r1[0]; dst_c[4] = r1[1]; dst_c[5] = r1[2];
                    dst_c[6] = r2[0]; dst_c[7] = r2[1]; dst_c[8] = r2[2];
                }
            }
        }
        float* out_tile = ws.buf_attn.data() + static_cast<size_t>(oh0) * 39 * 32;
        linear_fp32(ws.buf_tmp1.data(), rows, 72, embed_.conv4.w->fp32(), embed_.conv4.b->fp32(), out_tile, 32);
        swoosh_r_inplace(out_tile, static_cast<size_t>(rows) * 32);
    }

    // conv7: channel-last [h1, 39, 32] -> channel-last [T, 19, 128] via tiled im2col + Q8 I8MM / FP32
    tight_resize(ws.buf_a, static_cast<size_t>(T) * 19 * 128);
    ws.buf_tmp1.resize(static_cast<size_t>(kEmbedTile) * 19 * 288);
    for (int32_t oh0 = 0; oh0 < T; oh0 += kEmbedTile) {
        const int32_t tile_h = std::min(kEmbedTile, T - oh0);
        const int32_t rows = tile_h * 19;
        for (int32_t dh = 0; dh < tile_h; ++dh) {
            const int32_t ih0 = oh0 + dh;
            for (int32_t ow = 0; ow < 19; ++ow) {
                const int32_t iw0 = ow * 2;
                float* col = ws.buf_tmp1.data() + static_cast<size_t>(dh * 19 + ow) * 288;
                for (int32_t fh = 0; fh < 3; ++fh) {
                    const float* row_in = ws.buf_attn.data() + (static_cast<size_t>(ih0 + fh) * 39 + iw0) * 32;
                    std::memcpy(col + fh * 96, row_in, 96 * sizeof(float));  // 3 contiguous cols * 32 channels!
                }
            }
        }
        float* out_tile = ws.buf_a.data() + static_cast<size_t>(oh0) * 19 * 128;
        if (embed_.conv7_q8.valid()) {
            apply_linear_q8_mat(embed_.conv7_q8, embed_.conv7.b->fp32(), ws.buf_tmp1.data(), rows, out_tile, ws);
        } else {
            linear_fp32(ws.buf_tmp1.data(), rows, 288, embed_.conv7_w_hwic.data(), embed_.conv7.b->fp32(), out_tile, 128);
        }
        swoosh_r_inplace(out_tile, static_cast<size_t>(rows) * 128);
    }

    // ConvNeXt depthwise 7x7 directly on channel-last [T, 19, 128] -> ws.buf_attn [T, 19, 128]
    // Innermost c=0..128 loop is 100% unit-stride NEON FMA, with zero transpose!
    tight_resize(ws.buf_attn, static_cast<size_t>(T) * 19 * 128);
    {
        const float* dw_w = embed_.cn_dw_w_hwc.data();
        const float* dw_b = embed_.cn_dw.b->fp32();
        for (int32_t oh = 0; oh < T; ++oh) {
            const int32_t fh_lo = std::max(0, 3 - oh);
            const int32_t fh_hi = std::min(7, T - oh + 3);
            for (int32_t ow = 0; ow < 19; ++ow) {
                float* dst = ws.buf_attn.data() + static_cast<size_t>(oh * 19 + ow) * 128;
                std::memcpy(dst, dw_b, 128 * sizeof(float));
                const int32_t fw_lo = std::max(0, 3 - ow);
                const int32_t fw_hi = std::min(7, 19 - ow + 3);
                for (int32_t fh = fh_lo; fh < fh_hi; ++fh) {
                    const int32_t ih = oh + fh - 3;
                    for (int32_t fw = fw_lo; fw < fw_hi; ++fw) {
                        const int32_t iw = ow + fw - 3;
                        const float* __restrict__ src = ws.buf_a.data() + static_cast<size_t>(ih * 19 + iw) * 128;
                        const float* __restrict__ w_tap = dw_w + static_cast<size_t>(fh * 7 + fw) * 128;
                        float* __restrict__ dst_r = dst;
                        for (int32_t c = 0; c < 128; ++c) {
                            dst_r[c] += src[c] * w_tap[c];
                        }
                    }
                }
            }
        }
    }

    // Tiled ConvNeXt pointwise1 [128->384] + SwooshL -> pointwise2 [384->128] + residual -> embed.out [2432->128]
    ws.buf_b.resize(static_cast<size_t>(T) * 128);  // Final embed output [T, 128]
    ws.buf_c.resize(static_cast<size_t>(kEmbedTile) * 19 * 128);
    ws.buf_d.resize(static_cast<size_t>(kEmbedTile) * 19 * 384);
    ws.buf_tmp1.resize(static_cast<size_t>(kEmbedTile) * 2432);

    for (int32_t t0 = 0; t0 < T; t0 += kEmbedTile) {
        const int32_t tile_t = std::min(kEmbedTile, T - t0);
        const int32_t tile_tf = tile_t * 19;
        const float* dw_tile = ws.buf_attn.data() + static_cast<size_t>(t0) * 19 * 128;

        if (embed_.cn_pw1_q8.valid()) {
            apply_linear_q8_mat(embed_.cn_pw1_q8, embed_.cn_pw1.b->fp32(), dw_tile, tile_tf, ws.buf_d.data(), ws);
        } else {
            linear_fp32(dw_tile, tile_tf, 128, embed_.cn_pw1.w->fp32(), embed_.cn_pw1.b->fp32(), ws.buf_d.data(), 384);
        }
        swoosh_l_inplace(ws.buf_d.data(), static_cast<size_t>(tile_tf) * 384);
        if (embed_.cn_pw2_q8.valid()) {
            apply_linear_q8_mat(embed_.cn_pw2_q8, embed_.cn_pw2.b->fp32(), ws.buf_d.data(), tile_tf, ws.buf_c.data(), ws);
        } else {
            linear_fp32(ws.buf_d.data(), tile_tf, 384, embed_.cn_pw2.w->fp32(), embed_.cn_pw2.b->fp32(), ws.buf_c.data(), 128);
        }

        // Add channel-last residual from ws.buf_a [T, 19, 128] and permute [dt, f=19, c=128] -> [dt, c=128, f=19]
        for (int32_t dt = 0; dt < tile_t; ++dt) {
            float* dst_t = ws.buf_tmp1.data() + static_cast<size_t>(dt) * 2432;
            const float* res_t = ws.buf_a.data() + static_cast<size_t>(t0 + dt) * 19 * 128;
            const float* pw2_t = ws.buf_c.data() + static_cast<size_t>(dt) * 19 * 128;
            for (int32_t f = 0; f < 19; ++f) {
                const float* rf = res_t + f * 128;
                const float* pf = pw2_t + f * 128;
                for (int32_t c = 0; c < 128; ++c) {
                    dst_t[c * 19 + f] = rf[c] + pf[c];
                }
            }
        }

        apply_linear(embed_.out, ws.buf_tmp1.data(), tile_t, ws.buf_b.data() + static_cast<size_t>(t0) * 128, ws);
    }

    // Move embedded [T, 128] into ws.buf_a and apply BiasNorm
    ws.buf_a.resize(static_cast<size_t>(T) * 128);
    std::memcpy(ws.buf_a.data(), ws.buf_b.data(), static_cast<size_t>(T) * 128 * sizeof(float));
    apply_bias_norm_inplace(ws.buf_a.data(), T, 128, embed_.out_norm);

    // 2. Six Zipformer2 stages (buf_a holds current x [T, cur_dim])
    // Stage 0: dim=128, ds=1
    {
        const StageWeights& st = stages_[0];
        compute_compact_rel_pe(T, ws.buf_pe);
        for (int32_t l = 0; l < kLayersPerStage; ++l) {
            run_layer(ws.buf_a.data(), ws.buf_pe.data(), T, st.dim, st.heads, st.layers[l], ws);
        }
    }

    // Channel transition Stage 0 (128) -> Stage 1 (192): zero-pad [128..192)
    ws.buf_b.assign(static_cast<size_t>(T) * 192, 0.0f);
    for (int32_t t = 0; t < T; ++t) {
        std::memcpy(
            ws.buf_b.data() + static_cast<size_t>(t) * 192,
            ws.buf_a.data() + static_cast<size_t>(t) * 128,
            128 * sizeof(float));
    }
    ws.buf_a.swap(ws.buf_b);

    // Stages 1..4: dim=192, ds=2,4,8,4
    for (int32_t s = 1; s <= 4; ++s) {
        const StageWeights& st = stages_[s];
        const int32_t D = st.dim;
        ws.buf_stage_orig.assign(ws.buf_a.begin(), ws.buf_a.begin() + static_cast<size_t>(T) * D);

        int32_t T_ds = 0;
        ws.buf_b.resize(static_cast<size_t>((T + st.ds - 1) / st.ds) * D);
        simple_downsample(ws.buf_a.data(), T, D, st.ds, st.ds_w, ws.buf_b.data(), T_ds);

        compute_compact_rel_pe(T_ds, ws.buf_pe);
        for (int32_t l = 0; l < kLayersPerStage; ++l) {
            run_layer(ws.buf_b.data(), ws.buf_pe.data(), T_ds, D, st.heads, st.layers[l], ws);
        }

        simple_upsample(ws.buf_b.data(), T_ds, T, D, st.ds, ws.buf_a.data());
        apply_bypass_inplace(ws.buf_a.data(), ws.buf_stage_orig.data(), st.out_comb_scale, T, D);
    }

    // Save Stage 4 output [T, 192] for final concat with Stage 5 [T, 128]
    ws.buf_stage4.assign(ws.buf_a.begin(), ws.buf_a.begin() + static_cast<size_t>(T) * 192);

    // Channel transition Stage 4 (192) -> Stage 5 (128): slice [0..128)
    ws.buf_b.resize(static_cast<size_t>(T) * 128);
    for (int32_t t = 0; t < T; ++t) {
        std::memcpy(
            ws.buf_b.data() + static_cast<size_t>(t) * 128,
            ws.buf_stage4.data() + static_cast<size_t>(t) * 192,
            128 * sizeof(float));
    }
    ws.buf_a.swap(ws.buf_b);

    // Stage 5: dim=128, ds=2
    {
        const StageWeights& st = stages_[5];
        const int32_t D = st.dim;
        ws.buf_stage_orig.assign(ws.buf_a.begin(), ws.buf_a.begin() + static_cast<size_t>(T) * D);

        int32_t T_ds = 0;
        ws.buf_b.resize(static_cast<size_t>((T + st.ds - 1) / st.ds) * D);
        simple_downsample(ws.buf_a.data(), T, D, st.ds, st.ds_w, ws.buf_b.data(), T_ds);

        compute_compact_rel_pe(T_ds, ws.buf_pe);
        for (int32_t l = 0; l < kLayersPerStage; ++l) {
            run_layer(ws.buf_b.data(), ws.buf_pe.data(), T_ds, D, st.heads, st.layers[l], ws);
        }

        simple_upsample(ws.buf_b.data(), T_ds, T, D, st.ds, ws.buf_a.data());
        apply_bypass_inplace(ws.buf_a.data(), ws.buf_stage_orig.data(), st.out_comb_scale, T, D);
    }

    // Final encoder output [T, 192] = concat(stage5[0..128), stage4[128..192))
    ws.buf_b.resize(static_cast<size_t>(T) * 192);
    for (int32_t t = 0; t < T; ++t) {
        float* dst = ws.buf_b.data() + static_cast<size_t>(t) * 192;
        std::memcpy(dst, ws.buf_a.data() + static_cast<size_t>(t) * 128, 128 * sizeof(float));
        std::memcpy(dst + 128, ws.buf_stage4.data() + static_cast<size_t>(t) * 192 + 128, 64 * sizeof(float));
    }

    // 3. CTC linear head + LogSoftmax
    apply_linear(ctc_, ws.buf_b.data(), T, out_log_probs, ws);
    for (int32_t t = 0; t < T; ++t) {
        float* row = out_log_probs + static_cast<size_t>(t) * vocab_size_;
        float max_v = row[0];
        for (int32_t v = 1; v < vocab_size_; ++v) {
            if (row[v] > max_v) max_v = row[v];
        }
        float sum_e = 0.0f;
        for (int32_t v = 0; v < vocab_size_; ++v) {
            sum_e += std::exp(row[v] - max_v);
        }
        const float lse = max_v + std::log(sum_e);
        for (int32_t v = 0; v < vocab_size_; ++v) {
            row[v] -= lse;
        }
    }

    return T;
}

}  // namespace verdandi
