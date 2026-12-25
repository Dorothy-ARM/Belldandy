#ifndef VERDANDI_FAST_MATH_H_
#define VERDANDI_FAST_MATH_H_

#include <algorithm>
#include <cmath>
#include <cstdint>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace verdandi {

#if defined(__aarch64__)

// Fast 4-wide NEON exp(x) accurate to < 2e-7 relative error across [-87, 88].
static inline float32x4_t vexpq_f32_fast(float32x4_t x) {
    const float32x4_t lo = vdupq_n_f32(-87.33654475f);
    const float32x4_t hi = vdupq_n_f32(88.37626266f);
    x = vminq_f32(vmaxq_f32(x, lo), hi);

    const float32x4_t log2e = vdupq_n_f32(1.4426950408889634f);
    const float32x4_t ln2_hi = vdupq_n_f32(0.693359375f);
    const float32x4_t ln2_lo = vdupq_n_f32(-2.12194440e-4f);

    float32x4_t fx = vrndnq_f32(vmulq_f32(x, log2e));
    float32x4_t r = vfmsq_f32(x, fx, ln2_hi);
    r = vfmsq_f32(r, fx, ln2_lo);

    // Degree-5 Horner polynomial for exp(r) on [-ln2/2, ln2/2]
    float32x4_t p = vdupq_n_f32(1.9875691500e-4f);
    p = vfmaq_f32(vdupq_n_f32(1.3981999507e-3f), p, r);
    p = vfmaq_f32(vdupq_n_f32(8.3334519073e-3f), p, r);
    p = vfmaq_f32(vdupq_n_f32(4.1665795894e-2f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.6666665459e-1f), p, r);
    p = vfmaq_f32(vdupq_n_f32(5.0000001201e-1f), p, r);
    float32x4_t r2 = vmulq_f32(r, r);
    float32x4_t y = vaddq_f32(vfmaq_f32(r, p, r2), vdupq_n_f32(1.0f));

    int32x4_t n = vcvtq_s32_f32(fx);
    int32x4_t pow2n = vshlq_n_s32(vaddq_s32(n, vdupq_n_s32(127)), 23);
    return vmulq_f32(y, vreinterpretq_f32_s32(pow2n));
}

// Fast 4-wide NEON softplus(u) = max(u, 0) + log1p(exp(-|u|)), max abs err < 2e-7.
static inline float32x4_t vsoftplusq_f32_fast(float32x4_t u) {
    float32x4_t zero = vdupq_n_f32(0.0f);
    float32x4_t neg_abs = vnegq_f32(vabsq_f32(u));
    float32x4_t t = vexpq_f32_fast(neg_abs);  // t in (0, 1]
    // log(1 + t) = 2*y*(1 + y^2/3 + y^4/5 + y^6/7 + y^8/9 + y^10/11), y = t / (t + 2) in [0, 1/3]
    float32x4_t y = vdivq_f32(t, vaddq_f32(t, vdupq_n_f32(2.0f)));
    float32x4_t y2 = vmulq_f32(y, y);
    float32x4_t q = vdupq_n_f32(1.0f / 11.0f);
    q = vfmaq_f32(vdupq_n_f32(1.0f / 9.0f), q, y2);
    q = vfmaq_f32(vdupq_n_f32(1.0f / 7.0f), q, y2);
    q = vfmaq_f32(vdupq_n_f32(1.0f / 5.0f), q, y2);
    q = vfmaq_f32(vdupq_n_f32(1.0f / 3.0f), q, y2);
    q = vfmaq_f32(vdupq_n_f32(1.0f), q, y2);
    float32x4_t log1p_t = vmulq_f32(vaddq_f32(y, y), q);
    return vaddq_f32(vmaxq_f32(u, zero), log1p_t);
}

static inline float32x4_t vsigmoidq_f32_fast(float32x4_t x) {
    float32x4_t one = vdupq_n_f32(1.0f);
    float32x4_t e = vexpq_f32_fast(vnegq_f32(x));
    return vdivq_f32(one, vaddq_f32(one, e));
}

static inline float32x4_t vtanhq_f32_fast(float32x4_t x) {
    // tanh(x) = sign(x) * (1 - exp(-2|x|)) / (1 + exp(-2|x|))
    float32x4_t abs_x = vabsq_f32(x);
    float32x4_t e = vexpq_f32_fast(vmulq_f32(vdupq_n_f32(-2.0f), abs_x));
    float32x4_t one = vdupq_n_f32(1.0f);
    float32x4_t mag = vdivq_f32(vsubq_f32(one, e), vaddq_f32(one, e));
    uint32x4_t sign_mask = vdupq_n_u32(0x80000000U);
    uint32x4_t signed_bits = vorrq_u32(vandq_u32(vreinterpretq_u32_f32(x), sign_mask), vreinterpretq_u32_f32(mag));
    return vreinterpretq_f32_u32(signed_bits);
}

#endif  // __aarch64__

inline float softplus_scalar(float u) {
    if (u > 20.0f) return u;
    if (u < -20.0f) return std::exp(u);
    return std::max(0.0f, u) + std::log1p(std::exp(-std::fabs(u)));
}

inline void swoosh_r_inplace(float* x, size_t n) {
    size_t i = 0;
#if defined(__aarch64__)
    const float32x4_t v_shift = vdupq_n_f32(1.0f);
    const float32x4_t v_slope = vdupq_n_f32(0.08f);
    const float32x4_t v_bias = vdupq_n_f32(0.3132616877555847f);
    for (; i + 4 <= n; i += 4) {
        float32x4_t vx = vld1q_f32(x + i);
        float32x4_t sp = vsoftplusq_f32_fast(vsubq_f32(vx, v_shift));
        float32x4_t out = vsubq_f32(vfmsq_f32(sp, vx, v_slope), v_bias);
        vst1q_f32(x + i, out);
    }
#endif
    for (; i < n; ++i) {
        float v = x[i];
        x[i] = softplus_scalar(v - 1.0f) - 0.08f * v - 0.3132616877555847f;
    }
}

inline void swoosh_l_inplace(float* x, size_t n) {
    size_t i = 0;
#if defined(__aarch64__)
    const float32x4_t v_shift = vdupq_n_f32(4.0f);
    const float32x4_t v_slope = vdupq_n_f32(0.08f);
    const float32x4_t v_bias = vdupq_n_f32(0.035f);
    for (; i + 4 <= n; i += 4) {
        float32x4_t vx = vld1q_f32(x + i);
        float32x4_t sp = vsoftplusq_f32_fast(vsubq_f32(vx, v_shift));
        float32x4_t out = vsubq_f32(vfmsq_f32(sp, vx, v_slope), v_bias);
        vst1q_f32(x + i, out);
    }
#endif
    for (; i < n; ++i) {
        float v = x[i];
        x[i] = softplus_scalar(v - 4.0f) - 0.08f * v - 0.035f;
    }
}

inline void glu_sigmoid_row(const float* ab, float* dst, int32_t D) {
    const float* b = ab + D;
    int32_t c = 0;
#if defined(__aarch64__)
    for (; c + 4 <= D; c += 4) {
        float32x4_t va = vld1q_f32(ab + c);
        float32x4_t vb = vld1q_f32(b + c);
        vst1q_f32(dst + c, vmulq_f32(va, vsigmoidq_f32_fast(vb)));
    }
#endif
    for (; c < D; ++c) {
        float bv = b[c];
        float sig = (bv >= 0.0f) ? (1.0f / (1.0f + std::exp(-bv))) : (std::exp(bv) / (1.0f + std::exp(bv)));
        dst[c] = ab[c] * sig;
    }
}

inline void softmax_row_inplace(float* row, int32_t n) {
    if (n <= 0) return;
    float max_s = row[0];
    int32_t j = 0;
#if defined(__aarch64__)
    if (n >= 4) {
        float32x4_t vmax = vld1q_f32(row);
        for (j = 4; j + 4 <= n; j += 4) {
            vmax = vmaxq_f32(vmax, vld1q_f32(row + j));
        }
        max_s = vmaxvq_f32(vmax);
    }
#endif
    for (; j < n; ++j) {
        if (row[j] > max_s) max_s = row[j];
    }

    float sum_e = 0.0f;
    j = 0;
#if defined(__aarch64__)
    float32x4_t v_max = vdupq_n_f32(max_s);
    float32x4_t v_sum = vdupq_n_f32(0.0f);
    for (; j + 4 <= n; j += 4) {
        float32x4_t e = vexpq_f32_fast(vsubq_f32(vld1q_f32(row + j), v_max));
        vst1q_f32(row + j, e);
        v_sum = vaddq_f32(v_sum, e);
    }
    sum_e = vaddvq_f32(v_sum);
#endif
    for (; j < n; ++j) {
        float e = std::exp(row[j] - max_s);
        row[j] = e;
        sum_e += e;
    }

    const float inv_sum = 1.0f / sum_e;
    j = 0;
#if defined(__aarch64__)
    float32x4_t v_inv = vdupq_n_f32(inv_sum);
    for (; j + 4 <= n; j += 4) {
        vst1q_f32(row + j, vmulq_f32(vld1q_f32(row + j), v_inv));
    }
#endif
    for (; j < n; ++j) {
        row[j] *= inv_sum;
    }
}

}  // namespace verdandi

#endif  // VERDANDI_FAST_MATH_H_
