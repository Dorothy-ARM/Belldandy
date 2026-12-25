#include "gemm.h"

#if defined(__aarch64__)

#include <arm_neon.h>

namespace verdandi {

// 4x8 register-blocked ARMv8.6-A I8MM (SMMLA) GEMM with 16-byte vector loads:
// 16 vmmlaq_s32 instructions (512 int8 MACs) per k+=16 step with 4x arithmetic intensity!
void linear_q8_i8mm(
    const int8_t* Xq,
    const float* Xs,
    int32_t M,
    int32_t K,
    const int8_t* Wq,
    const float* Ws,
    const float* bias,
    float* Y,
    int32_t N) {
    int32_t m = 0;
    for (; m + 4 <= M; m += 4) {
        const int8_t* x0 = Xq + static_cast<size_t>(m + 0) * K;
        const int8_t* x1 = Xq + static_cast<size_t>(m + 1) * K;
        const int8_t* x2 = Xq + static_cast<size_t>(m + 2) * K;
        const int8_t* x3 = Xq + static_cast<size_t>(m + 3) * K;
        const float xs0 = Xs[m + 0], xs1 = Xs[m + 1], xs2 = Xs[m + 2], xs3 = Xs[m + 3];
        float* y0 = Y + static_cast<size_t>(m + 0) * N;
        float* y1 = Y + static_cast<size_t>(m + 1) * N;
        float* y2 = Y + static_cast<size_t>(m + 2) * N;
        float* y3 = Y + static_cast<size_t>(m + 3) * N;

        int32_t n = 0;
        for (; n + 8 <= N; n += 8) {
            const int8_t* w0 = Wq + static_cast<size_t>(n + 0) * K;
            const int8_t* w1 = Wq + static_cast<size_t>(n + 1) * K;
            const int8_t* w2 = Wq + static_cast<size_t>(n + 2) * K;
            const int8_t* w3 = Wq + static_cast<size_t>(n + 3) * K;
            const int8_t* w4 = Wq + static_cast<size_t>(n + 4) * K;
            const int8_t* w5 = Wq + static_cast<size_t>(n + 5) * K;
            const int8_t* w6 = Wq + static_cast<size_t>(n + 6) * K;
            const int8_t* w7 = Wq + static_cast<size_t>(n + 7) * K;

            int32x4_t c0_01 = vdupq_n_s32(0), c0_23 = vdupq_n_s32(0), c0_45 = vdupq_n_s32(0), c0_67 = vdupq_n_s32(0);
            int32x4_t c1_01 = vdupq_n_s32(0), c1_23 = vdupq_n_s32(0), c1_45 = vdupq_n_s32(0), c1_67 = vdupq_n_s32(0);

            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t vx0 = vld1q_s8(x0 + k);
                int8x16_t vx1 = vld1q_s8(x1 + k);
                int8x16_t vx2 = vld1q_s8(x2 + k);
                int8x16_t vx3 = vld1q_s8(x3 + k);

                int8x16_t a01_lo = vcombine_s8(vget_low_s8(vx0), vget_low_s8(vx1));
                int8x16_t a01_hi = vcombine_s8(vget_high_s8(vx0), vget_high_s8(vx1));
                int8x16_t a23_lo = vcombine_s8(vget_low_s8(vx2), vget_low_s8(vx3));
                int8x16_t a23_hi = vcombine_s8(vget_high_s8(vx2), vget_high_s8(vx3));

                auto step_pair = [&](const int8_t* wa, const int8_t* wb, int32x4_t& c0, int32x4_t& c1) {
                    int8x16_t vwa = vld1q_s8(wa + k);
                    int8x16_t vwb = vld1q_s8(wb + k);
                    int8x16_t b_lo = vcombine_s8(vget_low_s8(vwa), vget_low_s8(vwb));
                    int8x16_t b_hi = vcombine_s8(vget_high_s8(vwa), vget_high_s8(vwb));
                    c0 = vmmlaq_s32(c0, a01_lo, b_lo);
                    c0 = vmmlaq_s32(c0, a01_hi, b_hi);
                    c1 = vmmlaq_s32(c1, a23_lo, b_lo);
                    c1 = vmmlaq_s32(c1, a23_hi, b_hi);
                };
                step_pair(w0, w1, c0_01, c1_01);
                step_pair(w2, w3, c0_23, c1_23);
                step_pair(w4, w5, c0_45, c1_45);
                step_pair(w6, w7, c0_67, c1_67);
            }
            for (; k + 8 <= K; k += 8) {
                int8x16_t a01 = vcombine_s8(vld1_s8(x0 + k), vld1_s8(x1 + k));
                int8x16_t a23 = vcombine_s8(vld1_s8(x2 + k), vld1_s8(x3 + k));
                int8x16_t b01 = vcombine_s8(vld1_s8(w0 + k), vld1_s8(w1 + k));
                int8x16_t b23 = vcombine_s8(vld1_s8(w2 + k), vld1_s8(w3 + k));
                int8x16_t b45 = vcombine_s8(vld1_s8(w4 + k), vld1_s8(w5 + k));
                int8x16_t b67 = vcombine_s8(vld1_s8(w6 + k), vld1_s8(w7 + k));
                c0_01 = vmmlaq_s32(c0_01, a01, b01); c1_01 = vmmlaq_s32(c1_01, a23, b01);
                c0_23 = vmmlaq_s32(c0_23, a01, b23); c1_23 = vmmlaq_s32(c1_23, a23, b23);
                c0_45 = vmmlaq_s32(c0_45, a01, b45); c1_45 = vmmlaq_s32(c1_45, a23, b45);
                c0_67 = vmmlaq_s32(c0_67, a01, b67); c1_67 = vmmlaq_s32(c1_67, a23, b67);
            }

            auto store_pair = [&](int32_t col, int32x4_t c0, int32x4_t c1, const int8_t* wa, const int8_t* wb) {
                int32_t s00 = vgetq_lane_s32(c0, 0), s01 = vgetq_lane_s32(c0, 1);
                int32_t s10 = vgetq_lane_s32(c0, 2), s11 = vgetq_lane_s32(c0, 3);
                int32_t s20 = vgetq_lane_s32(c1, 0), s21 = vgetq_lane_s32(c1, 1);
                int32_t s30 = vgetq_lane_s32(c1, 2), s31 = vgetq_lane_s32(c1, 3);
                for (int32_t kt = k; kt < K; ++kt) {
                    int32_t ia0 = x0[kt], ia1 = x1[kt], ia2 = x2[kt], ia3 = x3[kt];
                    int32_t iwa = wa[kt], iwb = wb[kt];
                    s00 += ia0 * iwa; s01 += ia0 * iwb;
                    s10 += ia1 * iwa; s11 += ia1 * iwb;
                    s20 += ia2 * iwa; s21 += ia2 * iwb;
                    s30 += ia3 * iwa; s31 += ia3 * iwb;
                }
                const float wsa = Ws[col], wsb = Ws[col + 1];
                const float ba = bias ? bias[col] : 0.0f;
                const float bb = bias ? bias[col + 1] : 0.0f;
                y0[col] = static_cast<float>(s00) * xs0 * wsa + ba;
                y0[col + 1] = static_cast<float>(s01) * xs0 * wsb + bb;
                y1[col] = static_cast<float>(s10) * xs1 * wsa + ba;
                y1[col + 1] = static_cast<float>(s11) * xs1 * wsb + bb;
                y2[col] = static_cast<float>(s20) * xs2 * wsa + ba;
                y2[col + 1] = static_cast<float>(s21) * xs2 * wsb + bb;
                y3[col] = static_cast<float>(s30) * xs3 * wsa + ba;
                y3[col + 1] = static_cast<float>(s31) * xs3 * wsb + bb;
            };
            store_pair(n + 0, c0_01, c1_01, w0, w1);
            store_pair(n + 2, c0_23, c1_23, w2, w3);
            store_pair(n + 4, c0_45, c1_45, w4, w5);
            store_pair(n + 6, c0_67, c1_67, w6, w7);
        }

        for (; n < N; ++n) {
            const int8_t* wn = Wq + static_cast<size_t>(n) * K;
            int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0), a2 = vdupq_n_s32(0), a3 = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t vw = vld1q_s8(wn + k);
                a0 = vdotq_s32(a0, vld1q_s8(x0 + k), vw);
                a1 = vdotq_s32(a1, vld1q_s8(x1 + k), vw);
                a2 = vdotq_s32(a2, vld1q_s8(x2 + k), vw);
                a3 = vdotq_s32(a3, vld1q_s8(x3 + k), vw);
            }
            int32_t s0 = vaddvq_s32(a0), s1 = vaddvq_s32(a1), s2 = vaddvq_s32(a2), s3 = vaddvq_s32(a3);
            for (; k < K; ++k) {
                int32_t iw = wn[k];
                s0 += x0[k] * iw; s1 += x1[k] * iw; s2 += x2[k] * iw; s3 += x3[k] * iw;
            }
            const float ws = Ws[n];
            const float bn = bias ? bias[n] : 0.0f;
            y0[n] = static_cast<float>(s0) * xs0 * ws + bn;
            y1[n] = static_cast<float>(s1) * xs1 * ws + bn;
            y2[n] = static_cast<float>(s2) * xs2 * ws + bn;
            y3[n] = static_cast<float>(s3) * xs3 * ws + bn;
        }
    }

    // Remaining 1..3 rows of M
    for (; m + 2 <= M; m += 2) {
        const int8_t* x0 = Xq + static_cast<size_t>(m + 0) * K;
        const int8_t* x1 = Xq + static_cast<size_t>(m + 1) * K;
        const float xs0 = Xs[m + 0], xs1 = Xs[m + 1];
        float* y0 = Y + static_cast<size_t>(m + 0) * N;
        float* y1 = Y + static_cast<size_t>(m + 1) * N;
        int32_t n = 0;
        for (; n + 4 <= N; n += 4) {
            const int8_t* w0 = Wq + static_cast<size_t>(n + 0) * K;
            const int8_t* w1 = Wq + static_cast<size_t>(n + 1) * K;
            const int8_t* w2 = Wq + static_cast<size_t>(n + 2) * K;
            const int8_t* w3 = Wq + static_cast<size_t>(n + 3) * K;
            int32x4_t c01 = vdupq_n_s32(0), c23 = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 8 <= K; k += 8) {
                int8x16_t va = vcombine_s8(vld1_s8(x0 + k), vld1_s8(x1 + k));
                c01 = vmmlaq_s32(c01, va, vcombine_s8(vld1_s8(w0 + k), vld1_s8(w1 + k)));
                c23 = vmmlaq_s32(c23, va, vcombine_s8(vld1_s8(w2 + k), vld1_s8(w3 + k)));
            }
            int32_t s00 = vgetq_lane_s32(c01, 0), s01 = vgetq_lane_s32(c01, 1);
            int32_t s10 = vgetq_lane_s32(c01, 2), s11 = vgetq_lane_s32(c01, 3);
            int32_t s02 = vgetq_lane_s32(c23, 0), s03 = vgetq_lane_s32(c23, 1);
            int32_t s12 = vgetq_lane_s32(c23, 2), s13 = vgetq_lane_s32(c23, 3);
            for (; k < K; ++k) {
                int32_t ix0 = x0[k], ix1 = x1[k];
                s00 += ix0 * w0[k]; s01 += ix0 * w1[k]; s02 += ix0 * w2[k]; s03 += ix0 * w3[k];
                s10 += ix1 * w0[k]; s11 += ix1 * w1[k]; s12 += ix1 * w2[k]; s13 += ix1 * w3[k];
            }
            const float b0 = bias ? bias[n + 0] : 0.0f, b1 = bias ? bias[n + 1] : 0.0f;
            const float b2 = bias ? bias[n + 2] : 0.0f, b3 = bias ? bias[n + 3] : 0.0f;
            y0[n + 0] = static_cast<float>(s00) * xs0 * Ws[n + 0] + b0;
            y0[n + 1] = static_cast<float>(s01) * xs0 * Ws[n + 1] + b1;
            y0[n + 2] = static_cast<float>(s02) * xs0 * Ws[n + 2] + b2;
            y0[n + 3] = static_cast<float>(s03) * xs0 * Ws[n + 3] + b3;
            y1[n + 0] = static_cast<float>(s10) * xs1 * Ws[n + 0] + b0;
            y1[n + 1] = static_cast<float>(s11) * xs1 * Ws[n + 1] + b1;
            y1[n + 2] = static_cast<float>(s12) * xs1 * Ws[n + 2] + b2;
            y1[n + 3] = static_cast<float>(s13) * xs1 * Ws[n + 3] + b3;
        }
        for (; n < N; ++n) {
            const int8_t* wn = Wq + static_cast<size_t>(n) * K;
            int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t vw = vld1q_s8(wn + k);
                a0 = vdotq_s32(a0, vld1q_s8(x0 + k), vw);
                a1 = vdotq_s32(a1, vld1q_s8(x1 + k), vw);
            }
            int32_t s0 = vaddvq_s32(a0), s1 = vaddvq_s32(a1);
            for (; k < K; ++k) { s0 += x0[k] * wn[k]; s1 += x1[k] * wn[k]; }
            const float bn = bias ? bias[n] : 0.0f;
            y0[n] = static_cast<float>(s0) * xs0 * Ws[n] + bn;
            y1[n] = static_cast<float>(s1) * xs1 * Ws[n] + bn;
        }
    }
    for (; m < M; ++m) {
        const int8_t* x0 = Xq + static_cast<size_t>(m) * K;
        const float xs0 = Xs[m];
        float* y0 = Y + static_cast<size_t>(m) * N;
        for (int32_t n = 0; n < N; ++n) {
            const int8_t* wn = Wq + static_cast<size_t>(n) * K;
            int32x4_t acc = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                acc = vdotq_s32(acc, vld1q_s8(x0 + k), vld1q_s8(wn + k));
            }
            int32_t s = vaddvq_s32(acc);
            for (; k < K; ++k) s += static_cast<int32_t>(x0[k]) * wn[k];
            y0[n] = static_cast<float>(s) * xs0 * Ws[n] + (bias ? bias[n] : 0.0f);
        }
    }
}

}  // namespace verdandi

#endif  // __aarch64__
