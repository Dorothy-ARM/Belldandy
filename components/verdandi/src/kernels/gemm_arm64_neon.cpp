#include "gemm.h"

#if defined(__aarch64__)

#include <arm_neon.h>
#include <cmath>

namespace verdandi {

void quantize_rows_sym_i8_neon(
    const float* X,
    int32_t M,
    int32_t K,
    int8_t* Xq,
    float* Xs) {
    const int32x4_t vmin = vdupq_n_s32(-127);
    const int32x4_t vmax = vdupq_n_s32(127);
    for (int32_t m = 0; m < M; ++m) {
        const float* row = X + static_cast<size_t>(m) * K;
        float32x4_t vabs0 = vdupq_n_f32(0.0f);
        float32x4_t vabs1 = vdupq_n_f32(0.0f);
        int32_t k = 0;
        for (; k + 8 <= K; k += 8) {
            vabs0 = vmaxq_f32(vabs0, vabsq_f32(vld1q_f32(row + k)));
            vabs1 = vmaxq_f32(vabs1, vabsq_f32(vld1q_f32(row + k + 4)));
        }
        vabs0 = vmaxq_f32(vabs0, vabs1);
        for (; k + 4 <= K; k += 4) {
            vabs0 = vmaxq_f32(vabs0, vabsq_f32(vld1q_f32(row + k)));
        }
        float max_abs = vmaxvq_f32(vabs0);
        for (; k < K; ++k) {
            float a = std::fabs(row[k]);
            if (a > max_abs) max_abs = a;
        }
        const float scale = (max_abs > 0.0f) ? (max_abs / 127.0f) : 1.0f;
        const float inv = (max_abs > 0.0f) ? (127.0f / max_abs) : 0.0f;
        Xs[m] = scale;
        int8_t* dst = Xq + static_cast<size_t>(m) * K;

        const float32x4_t vinv = vdupq_n_f32(inv);
        k = 0;
        for (; k + 16 <= K; k += 16) {
            int32x4_t q0 = vminq_s32(vmaxq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 0), vinv)), vmin), vmax);
            int32x4_t q1 = vminq_s32(vmaxq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 4), vinv)), vmin), vmax);
            int32x4_t q2 = vminq_s32(vmaxq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 8), vinv)), vmin), vmax);
            int32x4_t q3 = vminq_s32(vmaxq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 12), vinv)), vmin), vmax);
            int16x8_t s01 = vcombine_s16(vqmovn_s32(q0), vqmovn_s32(q1));
            int16x8_t s23 = vcombine_s16(vqmovn_s32(q2), vqmovn_s32(q3));
            vst1q_s8(dst + k, vcombine_s8(vqmovn_s16(s01), vqmovn_s16(s23)));
        }
        for (; k + 8 <= K; k += 8) {
            int32x4_t q0 = vminq_s32(vmaxq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 0), vinv)), vmin), vmax);
            int32x4_t q1 = vminq_s32(vmaxq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 4), vinv)), vmin), vmax);
            vst1_s8(dst + k, vqmovn_s16(vcombine_s16(vqmovn_s32(q0), vqmovn_s32(q1))));
        }
        for (; k < K; ++k) {
            int32_t q = static_cast<int32_t>(std::lrintf(row[k] * inv));
            if (q > 127) q = 127;
            else if (q < -127) q = -127;
            dst[k] = static_cast<int8_t>(q);
        }
    }
}

// 4x4 register-blocked NEON FP32 GEMM: cuts weight bandwidth 4x vs 1x4.
void linear_fp32_neon(
    const float* X,
    int32_t M,
    int32_t K,
    const float* W,
    const float* bias,
    float* Y,
    int32_t N) {
    int32_t m = 0;
    for (; m + 4 <= M; m += 4) {
        const float* x0 = X + static_cast<size_t>(m + 0) * K;
        const float* x1 = X + static_cast<size_t>(m + 1) * K;
        const float* x2 = X + static_cast<size_t>(m + 2) * K;
        const float* x3 = X + static_cast<size_t>(m + 3) * K;
        float* y0 = Y + static_cast<size_t>(m + 0) * N;
        float* y1 = Y + static_cast<size_t>(m + 1) * N;
        float* y2 = Y + static_cast<size_t>(m + 2) * N;
        float* y3 = Y + static_cast<size_t>(m + 3) * N;

        int32_t n = 0;
        for (; n + 4 <= N; n += 4) {
            const float* w0 = W + static_cast<size_t>(n + 0) * K;
            const float* w1 = W + static_cast<size_t>(n + 1) * K;
            const float* w2 = W + static_cast<size_t>(n + 2) * K;
            const float* w3 = W + static_cast<size_t>(n + 3) * K;

            float32x4_t c00 = vdupq_n_f32(0.0f), c01 = vdupq_n_f32(0.0f), c02 = vdupq_n_f32(0.0f), c03 = vdupq_n_f32(0.0f);
            float32x4_t c10 = vdupq_n_f32(0.0f), c11 = vdupq_n_f32(0.0f), c12 = vdupq_n_f32(0.0f), c13 = vdupq_n_f32(0.0f);
            float32x4_t c20 = vdupq_n_f32(0.0f), c21 = vdupq_n_f32(0.0f), c22 = vdupq_n_f32(0.0f), c23 = vdupq_n_f32(0.0f);
            float32x4_t c30 = vdupq_n_f32(0.0f), c31 = vdupq_n_f32(0.0f), c32 = vdupq_n_f32(0.0f), c33 = vdupq_n_f32(0.0f);

            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                float32x4_t vx0 = vld1q_f32(x0 + k);
                float32x4_t vx1 = vld1q_f32(x1 + k);
                float32x4_t vx2 = vld1q_f32(x2 + k);
                float32x4_t vx3 = vld1q_f32(x3 + k);

                float32x4_t vw0 = vld1q_f32(w0 + k);
                c00 = vfmaq_f32(c00, vx0, vw0);
                c10 = vfmaq_f32(c10, vx1, vw0);
                c20 = vfmaq_f32(c20, vx2, vw0);
                c30 = vfmaq_f32(c30, vx3, vw0);

                float32x4_t vw1 = vld1q_f32(w1 + k);
                c01 = vfmaq_f32(c01, vx0, vw1);
                c11 = vfmaq_f32(c11, vx1, vw1);
                c21 = vfmaq_f32(c21, vx2, vw1);
                c31 = vfmaq_f32(c31, vx3, vw1);

                float32x4_t vw2 = vld1q_f32(w2 + k);
                c02 = vfmaq_f32(c02, vx0, vw2);
                c12 = vfmaq_f32(c12, vx1, vw2);
                c22 = vfmaq_f32(c22, vx2, vw2);
                c32 = vfmaq_f32(c32, vx3, vw2);

                float32x4_t vw3 = vld1q_f32(w3 + k);
                c03 = vfmaq_f32(c03, vx0, vw3);
                c13 = vfmaq_f32(c13, vx1, vw3);
                c23 = vfmaq_f32(c23, vx2, vw3);
                c33 = vfmaq_f32(c33, vx3, vw3);
            }

            float s00 = vaddvq_f32(c00), s01 = vaddvq_f32(c01), s02 = vaddvq_f32(c02), s03 = vaddvq_f32(c03);
            float s10 = vaddvq_f32(c10), s11 = vaddvq_f32(c11), s12 = vaddvq_f32(c12), s13 = vaddvq_f32(c13);
            float s20 = vaddvq_f32(c20), s21 = vaddvq_f32(c21), s22 = vaddvq_f32(c22), s23 = vaddvq_f32(c23);
            float s30 = vaddvq_f32(c30), s31 = vaddvq_f32(c31), s32 = vaddvq_f32(c32), s33 = vaddvq_f32(c33);
            for (; k < K; ++k) {
                float a0 = x0[k], a1 = x1[k], a2 = x2[k], a3 = x3[k];
                float b0 = w0[k], b1 = w1[k], b2 = w2[k], b3 = w3[k];
                s00 += a0 * b0; s01 += a0 * b1; s02 += a0 * b2; s03 += a0 * b3;
                s10 += a1 * b0; s11 += a1 * b1; s12 += a1 * b2; s13 += a1 * b3;
                s20 += a2 * b0; s21 += a2 * b1; s22 += a2 * b2; s23 += a2 * b3;
                s30 += a3 * b0; s31 += a3 * b1; s32 += a3 * b2; s33 += a3 * b3;
            }
            const float b0 = bias ? bias[n + 0] : 0.0f;
            const float b1 = bias ? bias[n + 1] : 0.0f;
            const float b2 = bias ? bias[n + 2] : 0.0f;
            const float b3 = bias ? bias[n + 3] : 0.0f;
            y0[n + 0] = s00 + b0; y0[n + 1] = s01 + b1; y0[n + 2] = s02 + b2; y0[n + 3] = s03 + b3;
            y1[n + 0] = s10 + b0; y1[n + 1] = s11 + b1; y1[n + 2] = s12 + b2; y1[n + 3] = s13 + b3;
            y2[n + 0] = s20 + b0; y2[n + 1] = s21 + b1; y2[n + 2] = s22 + b2; y2[n + 3] = s23 + b3;
            y3[n + 0] = s30 + b0; y3[n + 1] = s31 + b1; y3[n + 2] = s32 + b2; y3[n + 3] = s33 + b3;
        }

        for (; n < N; ++n) {
            const float* wn = W + static_cast<size_t>(n) * K;
            float32x4_t c0 = vdupq_n_f32(0.0f), c1 = vdupq_n_f32(0.0f), c2 = vdupq_n_f32(0.0f), c3 = vdupq_n_f32(0.0f);
            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                float32x4_t vw = vld1q_f32(wn + k);
                c0 = vfmaq_f32(c0, vld1q_f32(x0 + k), vw);
                c1 = vfmaq_f32(c1, vld1q_f32(x1 + k), vw);
                c2 = vfmaq_f32(c2, vld1q_f32(x2 + k), vw);
                c3 = vfmaq_f32(c3, vld1q_f32(x3 + k), vw);
            }
            float s0 = vaddvq_f32(c0), s1 = vaddvq_f32(c1), s2 = vaddvq_f32(c2), s3 = vaddvq_f32(c3);
            for (; k < K; ++k) {
                float bw = wn[k];
                s0 += x0[k] * bw; s1 += x1[k] * bw; s2 += x2[k] * bw; s3 += x3[k] * bw;
            }
            const float bn = bias ? bias[n] : 0.0f;
            y0[n] = s0 + bn; y1[n] = s1 + bn; y2[n] = s2 + bn; y3[n] = s3 + bn;
        }
    }

    for (; m < M; ++m) {
        const float* xrow = X + static_cast<size_t>(m) * K;
        float* yrow = Y + static_cast<size_t>(m) * N;
        int32_t n = 0;
        for (; n + 4 <= N; n += 4) {
            const float* w0 = W + static_cast<size_t>(n + 0) * K;
            const float* w1 = W + static_cast<size_t>(n + 1) * K;
            const float* w2 = W + static_cast<size_t>(n + 2) * K;
            const float* w3 = W + static_cast<size_t>(n + 3) * K;
            float32x4_t acc0 = vdupq_n_f32(0.0f), acc1 = vdupq_n_f32(0.0f), acc2 = vdupq_n_f32(0.0f), acc3 = vdupq_n_f32(0.0f);
            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                float32x4_t xv = vld1q_f32(xrow + k);
                acc0 = vfmaq_f32(acc0, xv, vld1q_f32(w0 + k));
                acc1 = vfmaq_f32(acc1, xv, vld1q_f32(w1 + k));
                acc2 = vfmaq_f32(acc2, xv, vld1q_f32(w2 + k));
                acc3 = vfmaq_f32(acc3, xv, vld1q_f32(w3 + k));
            }
            float s0 = vaddvq_f32(acc0), s1 = vaddvq_f32(acc1), s2 = vaddvq_f32(acc2), s3 = vaddvq_f32(acc3);
            for (; k < K; ++k) {
                float xv = xrow[k];
                s0 += xv * w0[k]; s1 += xv * w1[k]; s2 += xv * w2[k]; s3 += xv * w3[k];
            }
            if (bias != nullptr) {
                s0 += bias[n + 0]; s1 += bias[n + 1]; s2 += bias[n + 2]; s3 += bias[n + 3];
            }
            yrow[n + 0] = s0; yrow[n + 1] = s1; yrow[n + 2] = s2; yrow[n + 3] = s3;
        }
        for (; n < N; ++n) {
            const float* wrow = W + static_cast<size_t>(n) * K;
            float32x4_t acc = vdupq_n_f32(0.0f);
            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                acc = vfmaq_f32(acc, vld1q_f32(xrow + k), vld1q_f32(wrow + k));
            }
            float s = vaddvq_f32(acc);
            for (; k < K; ++k) s += xrow[k] * wrow[k];
            if (bias != nullptr) s += bias[n];
            yrow[n] = s;
        }
    }
}

void linear_q8_neon(
    const int8_t* Xq,
    const float* Xs,
    int32_t M,
    int32_t K,
    const int8_t* Wq,
    const float* Ws,
    const float* bias,
    float* Y,
    int32_t N) {
    for (int32_t m = 0; m < M; ++m) {
        const int8_t* xrow = Xq + static_cast<size_t>(m) * K;
        const float xs = Xs[m];
        float* yrow = Y + static_cast<size_t>(m) * N;

        int32_t n = 0;
        for (; n + 4 <= N; n += 4) {
            const int8_t* w0 = Wq + static_cast<size_t>(n + 0) * K;
            const int8_t* w1 = Wq + static_cast<size_t>(n + 1) * K;
            const int8_t* w2 = Wq + static_cast<size_t>(n + 2) * K;
            const int8_t* w3 = Wq + static_cast<size_t>(n + 3) * K;

            int32x4_t acc0 = vdupq_n_s32(0), acc1 = vdupq_n_s32(0), acc2 = vdupq_n_s32(0), acc3 = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t xv = vld1q_s8(xrow + k);
                int8x8_t xlo = vget_low_s8(xv);
                int8x8_t xhi = vget_high_s8(xv);
                auto mac16 = [&](const int8_t* wptr, int32x4_t& acc) {
                    int8x16_t wv = vld1q_s8(wptr + k);
                    acc = vpadalq_s16(acc, vmull_s8(xlo, vget_low_s8(wv)));
                    acc = vpadalq_s16(acc, vmull_s8(xhi, vget_high_s8(wv)));
                };
                mac16(w0, acc0); mac16(w1, acc1); mac16(w2, acc2); mac16(w3, acc3);
            }
            int32_t s0 = vaddvq_s32(acc0), s1 = vaddvq_s32(acc1), s2 = vaddvq_s32(acc2), s3 = vaddvq_s32(acc3);
            for (; k < K; ++k) {
                int32_t xv = xrow[k];
                s0 += xv * w0[k]; s1 += xv * w1[k]; s2 += xv * w2[k]; s3 += xv * w3[k];
            }
            float v0 = static_cast<float>(s0) * xs * Ws[n + 0];
            float v1 = static_cast<float>(s1) * xs * Ws[n + 1];
            float v2 = static_cast<float>(s2) * xs * Ws[n + 2];
            float v3 = static_cast<float>(s3) * xs * Ws[n + 3];
            if (bias != nullptr) {
                v0 += bias[n + 0]; v1 += bias[n + 1]; v2 += bias[n + 2]; v3 += bias[n + 3];
            }
            yrow[n + 0] = v0; yrow[n + 1] = v1; yrow[n + 2] = v2; yrow[n + 3] = v3;
        }
        for (; n < N; ++n) {
            const int8_t* wrow = Wq + static_cast<size_t>(n) * K;
            int32x4_t acc = vdupq_n_s32(0);
            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t xv = vld1q_s8(xrow + k);
                int8x16_t wv = vld1q_s8(wrow + k);
                acc = vpadalq_s16(acc, vmull_s8(vget_low_s8(xv), vget_low_s8(wv)));
                acc = vpadalq_s16(acc, vmull_s8(vget_high_s8(xv), vget_high_s8(wv)));
            }
            int32_t s = vaddvq_s32(acc);
            for (; k < K; ++k) s += static_cast<int32_t>(xrow[k]) * wrow[k];
            float v = static_cast<float>(s) * xs * Ws[n];
            if (bias != nullptr) v += bias[n];
            yrow[n] = v;
        }
    }
}

}  // namespace verdandi

#endif  // __aarch64__
