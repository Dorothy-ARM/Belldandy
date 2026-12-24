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
        float32x4_t vabs_max = vdupq_n_f32(0.0f);
        int32_t k = 0;
        for (; k + 4 <= K; k += 4) {
            vabs_max = vmaxq_f32(vabs_max, vabsq_f32(vld1q_f32(row + k)));
        }
        float max_abs = vmaxvq_f32(vabs_max);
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
        for (; k + 8 <= K; k += 8) {
            int32x4_t q0 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k), vinv));
            int32x4_t q1 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(row + k + 4), vinv));
            q0 = vminq_s32(vmaxq_s32(q0, vmin), vmax);
            q1 = vminq_s32(vmaxq_s32(q1, vmin), vmax);
            int16x8_t q16 = vcombine_s16(vqmovn_s32(q0), vqmovn_s32(q1));
            vst1_s8(dst + k, vqmovn_s16(q16));
        }
        for (; k < K; ++k) {
            int32_t q = static_cast<int32_t>(std::lrintf(row[k] * inv));
            if (q > 127) q = 127;
            else if (q < -127) q = -127;
            dst[k] = static_cast<int8_t>(q);
        }
    }
}

void linear_fp32_neon(
    const float* X,
    int32_t M,
    int32_t K,
    const float* W,
    const float* bias,
    float* Y,
    int32_t N) {
    for (int32_t m = 0; m < M; ++m) {
        const float* xrow = X + static_cast<size_t>(m) * K;
        float* yrow = Y + static_cast<size_t>(m) * N;

        int32_t n = 0;
        for (; n + 4 <= N; n += 4) {
            const float* w0 = W + static_cast<size_t>(n + 0) * K;
            const float* w1 = W + static_cast<size_t>(n + 1) * K;
            const float* w2 = W + static_cast<size_t>(n + 2) * K;
            const float* w3 = W + static_cast<size_t>(n + 3) * K;

            float32x4_t acc0 = vdupq_n_f32(0.0f);
            float32x4_t acc1 = vdupq_n_f32(0.0f);
            float32x4_t acc2 = vdupq_n_f32(0.0f);
            float32x4_t acc3 = vdupq_n_f32(0.0f);

            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                float32x4_t xv = vld1q_f32(xrow + k);
                acc0 = vfmaq_f32(acc0, xv, vld1q_f32(w0 + k));
                acc1 = vfmaq_f32(acc1, xv, vld1q_f32(w1 + k));
                acc2 = vfmaq_f32(acc2, xv, vld1q_f32(w2 + k));
                acc3 = vfmaq_f32(acc3, xv, vld1q_f32(w3 + k));
            }

            float s0 = vaddvq_f32(acc0);
            float s1 = vaddvq_f32(acc1);
            float s2 = vaddvq_f32(acc2);
            float s3 = vaddvq_f32(acc3);
            for (; k < K; ++k) {
                float xv = xrow[k];
                s0 += xv * w0[k];
                s1 += xv * w1[k];
                s2 += xv * w2[k];
                s3 += xv * w3[k];
            }
            if (bias != nullptr) {
                s0 += bias[n + 0];
                s1 += bias[n + 1];
                s2 += bias[n + 2];
                s3 += bias[n + 3];
            }
            yrow[n + 0] = s0;
            yrow[n + 1] = s1;
            yrow[n + 2] = s2;
            yrow[n + 3] = s3;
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

            int32x4_t acc0 = vdupq_n_s32(0);
            int32x4_t acc1 = vdupq_n_s32(0);
            int32x4_t acc2 = vdupq_n_s32(0);
            int32x4_t acc3 = vdupq_n_s32(0);

            int32_t k = 0;
            for (; k + 16 <= K; k += 16) {
                int8x16_t xv = vld1q_s8(xrow + k);
                int8x8_t xlo = vget_low_s8(xv);
                int8x8_t xhi = vget_high_s8(xv);

                auto mac16 = [&](const int8_t* wptr, int32x4_t& acc) {
                    int8x16_t wv = vld1q_s8(wptr + k);
                    int16x8_t p0 = vmull_s8(xlo, vget_low_s8(wv));
                    int16x8_t p1 = vmull_s8(xhi, vget_high_s8(wv));
                    acc = vpadalq_s16(acc, p0);
                    acc = vpadalq_s16(acc, p1);
                };
                mac16(w0, acc0);
                mac16(w1, acc1);
                mac16(w2, acc2);
                mac16(w3, acc3);
            }

            int32_t s0 = vaddvq_s32(acc0);
            int32_t s1 = vaddvq_s32(acc1);
            int32_t s2 = vaddvq_s32(acc2);
            int32_t s3 = vaddvq_s32(acc3);
            for (; k < K; ++k) {
                int32_t xv = static_cast<int32_t>(xrow[k]);
                s0 += xv * static_cast<int32_t>(w0[k]);
                s1 += xv * static_cast<int32_t>(w1[k]);
                s2 += xv * static_cast<int32_t>(w2[k]);
                s3 += xv * static_cast<int32_t>(w3[k]);
            }

            float v0 = static_cast<float>(s0) * xs * Ws[n + 0];
            float v1 = static_cast<float>(s1) * xs * Ws[n + 1];
            float v2 = static_cast<float>(s2) * xs * Ws[n + 2];
            float v3 = static_cast<float>(s3) * xs * Ws[n + 3];
            if (bias != nullptr) {
                v0 += bias[n + 0];
                v1 += bias[n + 1];
                v2 += bias[n + 2];
                v3 += bias[n + 3];
            }
            yrow[n + 0] = v0;
            yrow[n + 1] = v1;
            yrow[n + 2] = v2;
            yrow[n + 3] = v3;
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
            for (; k < K; ++k) s += static_cast<int32_t>(xrow[k]) * static_cast<int32_t>(wrow[k]);
            float v = static_cast<float>(s) * xs * Ws[n];
            if (bias != nullptr) v += bias[n];
            yrow[n] = v;
        }
    }
}

}  // namespace verdandi

#endif  // __aarch64__
