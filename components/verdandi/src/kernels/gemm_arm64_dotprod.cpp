#include "gemm.h"

#if defined(__aarch64__)

#include <arm_neon.h>

namespace verdandi {

// 4x4 register-blocked DotProd GEMM.
void linear_q8_dotprod(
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
        for (; n + 4 <= N; n += 4) {
            const int8_t* w0 = Wq + static_cast<size_t>(n + 0) * K;
            const int8_t* w1 = Wq + static_cast<size_t>(n + 1) * K;
            const int8_t* w2 = Wq + static_cast<size_t>(n + 2) * K;
            const int8_t* w3 = Wq + static_cast<size_t>(n + 3) * K;

            int32x4_t a00 = vdupq_n_s32(0), a01 = vdupq_n_s32(0), a02 = vdupq_n_s32(0), a03 = vdupq_n_s32(0);
            int32x4_t a10 = vdupq_n_s32(0), a11 = vdupq_n_s32(0), a12 = vdupq_n_s32(0), a13 = vdupq_n_s32(0);
            int32x4_t a20 = vdupq_n_s32(0), a21 = vdupq_n_s32(0), a22 = vdupq_n_s32(0), a23 = vdupq_n_s32(0);
            int32x4_t a30 = vdupq_n_s32(0), a31 = vdupq_n_s32(0), a32 = vdupq_n_s32(0), a33 = vdupq_n_s32(0);

            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t vx0 = vld1q_s8(x0 + k);
                int8x16_t vx1 = vld1q_s8(x1 + k);
                int8x16_t vx2 = vld1q_s8(x2 + k);
                int8x16_t vx3 = vld1q_s8(x3 + k);

                int8x16_t vw0 = vld1q_s8(w0 + k);
                a00 = vdotq_s32(a00, vx0, vw0); a10 = vdotq_s32(a10, vx1, vw0);
                a20 = vdotq_s32(a20, vx2, vw0); a30 = vdotq_s32(a30, vx3, vw0);

                int8x16_t vw1 = vld1q_s8(w1 + k);
                a01 = vdotq_s32(a01, vx0, vw1); a11 = vdotq_s32(a11, vx1, vw1);
                a21 = vdotq_s32(a21, vx2, vw1); a31 = vdotq_s32(a31, vx3, vw1);

                int8x16_t vw2 = vld1q_s8(w2 + k);
                a02 = vdotq_s32(a02, vx0, vw2); a12 = vdotq_s32(a12, vx1, vw2);
                a22 = vdotq_s32(a22, vx2, vw2); a32 = vdotq_s32(a32, vx3, vw2);

                int8x16_t vw3 = vld1q_s8(w3 + k);
                a03 = vdotq_s32(a03, vx0, vw3); a13 = vdotq_s32(a13, vx1, vw3);
                a23 = vdotq_s32(a23, vx2, vw3); a33 = vdotq_s32(a33, vx3, vw3);
            }

            int32_t s00 = vaddvq_s32(a00), s01 = vaddvq_s32(a01), s02 = vaddvq_s32(a02), s03 = vaddvq_s32(a03);
            int32_t s10 = vaddvq_s32(a10), s11 = vaddvq_s32(a11), s12 = vaddvq_s32(a12), s13 = vaddvq_s32(a13);
            int32_t s20 = vaddvq_s32(a20), s21 = vaddvq_s32(a21), s22 = vaddvq_s32(a22), s23 = vaddvq_s32(a23);
            int32_t s30 = vaddvq_s32(a30), s31 = vaddvq_s32(a31), s32 = vaddvq_s32(a32), s33 = vaddvq_s32(a33);
            for (; k < K; ++k) {
                int32_t ix0 = x0[k], ix1 = x1[k], ix2 = x2[k], ix3 = x3[k];
                int32_t iw0 = w0[k], iw1 = w1[k], iw2 = w2[k], iw3 = w3[k];
                s00 += ix0 * iw0; s01 += ix0 * iw1; s02 += ix0 * iw2; s03 += ix0 * iw3;
                s10 += ix1 * iw0; s11 += ix1 * iw1; s12 += ix1 * iw2; s13 += ix1 * iw3;
                s20 += ix2 * iw0; s21 += ix2 * iw1; s22 += ix2 * iw2; s23 += ix2 * iw3;
                s30 += ix3 * iw0; s31 += ix3 * iw1; s32 += ix3 * iw2; s33 += ix3 * iw3;
            }
            const float b0 = bias ? bias[n + 0] : 0.0f, b1 = bias ? bias[n + 1] : 0.0f;
            const float b2 = bias ? bias[n + 2] : 0.0f, b3 = bias ? bias[n + 3] : 0.0f;
            const float ws0 = Ws[n + 0], ws1 = Ws[n + 1], ws2 = Ws[n + 2], ws3 = Ws[n + 3];
            y0[n + 0] = s00 * xs0 * ws0 + b0; y0[n + 1] = s01 * xs0 * ws1 + b1; y0[n + 2] = s02 * xs0 * ws2 + b2; y0[n + 3] = s03 * xs0 * ws3 + b3;
            y1[n + 0] = s10 * xs1 * ws0 + b0; y1[n + 1] = s11 * xs1 * ws1 + b1; y1[n + 2] = s12 * xs1 * ws2 + b2; y1[n + 3] = s13 * xs1 * ws3 + b3;
            y2[n + 0] = s20 * xs2 * ws0 + b0; y2[n + 1] = s21 * xs2 * ws1 + b1; y2[n + 2] = s22 * xs2 * ws2 + b2; y2[n + 3] = s23 * xs2 * ws3 + b3;
            y3[n + 0] = s30 * xs3 * ws0 + b0; y3[n + 1] = s31 * xs3 * ws1 + b1; y3[n + 2] = s32 * xs3 * ws2 + b2; y3[n + 3] = s33 * xs3 * ws3 + b3;
        }
        for (; n < N; ++n) {
            const int8_t* wn = Wq + static_cast<size_t>(n) * K;
            int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0), a2 = vdupq_n_s32(0), a3 = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t vw = vld1q_s8(wn + k);
                a0 = vdotq_s32(a0, vld1q_s8(x0 + k), vw); a1 = vdotq_s32(a1, vld1q_s8(x1 + k), vw);
                a2 = vdotq_s32(a2, vld1q_s8(x2 + k), vw); a3 = vdotq_s32(a3, vld1q_s8(x3 + k), vw);
            }
            int32_t s0 = vaddvq_s32(a0), s1 = vaddvq_s32(a1), s2 = vaddvq_s32(a2), s3 = vaddvq_s32(a3);
            for (; k < K; ++k) {
                int32_t iw = wn[k];
                s0 += x0[k] * iw; s1 += x1[k] * iw; s2 += x2[k] * iw; s3 += x3[k] * iw;
            }
            const float bn = bias ? bias[n] : 0.0f;
            y0[n] = s0 * xs0 * Ws[n] + bn; y1[n] = s1 * xs1 * Ws[n] + bn;
            y2[n] = s2 * xs2 * Ws[n] + bn; y3[n] = s3 * xs3 * Ws[n] + bn;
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
