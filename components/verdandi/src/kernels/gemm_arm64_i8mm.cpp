#include "gemm.h"

#if defined(__aarch64__)

#include <arm_neon.h>

namespace verdandi {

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
    for (; m + 2 <= M; m += 2) {
        const int8_t* x0 = Xq + static_cast<size_t>(m + 0) * K;
        const int8_t* x1 = Xq + static_cast<size_t>(m + 1) * K;
        const float xs0 = Xs[m + 0];
        const float xs1 = Xs[m + 1];
        float* y0 = Y + static_cast<size_t>(m + 0) * N;
        float* y1 = Y + static_cast<size_t>(m + 1) * N;

        int32_t n = 0;
        for (; n + 4 <= N; n += 4) {
            const int8_t* w0 = Wq + static_cast<size_t>(n + 0) * K;
            const int8_t* w1 = Wq + static_cast<size_t>(n + 1) * K;
            const int8_t* w2 = Wq + static_cast<size_t>(n + 2) * K;
            const int8_t* w3 = Wq + static_cast<size_t>(n + 3) * K;

            int32x4_t c01 = vdupq_n_s32(0);  // [m0n0, m0n1, m1n0, m1n1]
            int32x4_t c23 = vdupq_n_s32(0);  // [m0n2, m0n3, m1n2, m1n3]

            int32_t k = 0;
            for (; k + 8 <= K; k += 8) {
                int8x16_t va = vcombine_s8(vld1_s8(x0 + k), vld1_s8(x1 + k));
                int8x16_t vb01 = vcombine_s8(vld1_s8(w0 + k), vld1_s8(w1 + k));
                int8x16_t vb23 = vcombine_s8(vld1_s8(w2 + k), vld1_s8(w3 + k));
                c01 = vmmlaq_s32(c01, va, vb01);
                c23 = vmmlaq_s32(c23, va, vb23);
            }

            int32_t s00 = vgetq_lane_s32(c01, 0);
            int32_t s01 = vgetq_lane_s32(c01, 1);
            int32_t s10 = vgetq_lane_s32(c01, 2);
            int32_t s11 = vgetq_lane_s32(c01, 3);
            int32_t s02 = vgetq_lane_s32(c23, 0);
            int32_t s03 = vgetq_lane_s32(c23, 1);
            int32_t s12 = vgetq_lane_s32(c23, 2);
            int32_t s13 = vgetq_lane_s32(c23, 3);

            for (; k < K; ++k) {
                int32_t ix0 = x0[k], ix1 = x1[k];
                int32_t iw0 = w0[k], iw1 = w1[k], iw2 = w2[k], iw3 = w3[k];
                s00 += ix0 * iw0; s01 += ix0 * iw1; s02 += ix0 * iw2; s03 += ix0 * iw3;
                s10 += ix1 * iw0; s11 += ix1 * iw1; s12 += ix1 * iw2; s13 += ix1 * iw3;
            }

            const float b0 = bias ? bias[n + 0] : 0.0f;
            const float b1 = bias ? bias[n + 1] : 0.0f;
            const float b2 = bias ? bias[n + 2] : 0.0f;
            const float b3 = bias ? bias[n + 3] : 0.0f;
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
            for (; k < K; ++k) {
                s0 += static_cast<int32_t>(x0[k]) * wn[k];
                s1 += static_cast<int32_t>(x1[k]) * wn[k];
            }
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
