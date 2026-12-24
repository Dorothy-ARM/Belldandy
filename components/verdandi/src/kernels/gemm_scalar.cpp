#include "gemm.h"

#include <algorithm>
#include <cmath>

#if defined(__aarch64__) && (defined(__linux__) || defined(__ANDROID__))
#include <sys/auxv.h>
#endif

namespace verdandi {

namespace {

enum class IsaLevel {
    Scalar,
    Arm64Neon,
    Arm64DotProd,
    Arm64I8mm,
};

IsaLevel detect_isa() {
#if defined(__aarch64__)
#if defined(__linux__) || defined(__ANDROID__)
    // Linux ARM64 ELF HWCAP constants (Documentation/arch/arm64/elf_hwcaps.rst):
    //   HWCAP_ASIMDDP = 1 << 20
    //   HWCAP2_I8MM   = 1 << 13
    // Strictly never checks or uses SME / SME2.
    const unsigned long hwcap = getauxval(AT_HWCAP);
    const unsigned long hwcap2 = getauxval(AT_HWCAP2);
    constexpr unsigned long kHwcapAsimddp = 1UL << 20;
    constexpr unsigned long kHwcap2I8mm = 1UL << 13;
    if ((hwcap2 & kHwcap2I8mm) != 0UL && (hwcap & kHwcapAsimddp) != 0UL) {
        return IsaLevel::Arm64I8mm;
    }
    if ((hwcap & kHwcapAsimddp) != 0UL) {
        return IsaLevel::Arm64DotProd;
    }
#endif
    return IsaLevel::Arm64Neon;
#else
    return IsaLevel::Scalar;
#endif
}

IsaLevel active_isa() {
    static const IsaLevel level = detect_isa();
    return level;
}

#if !defined(__aarch64__)
void quantize_rows_sym_i8(
    const float* X,
    int32_t M,
    int32_t K,
    int8_t* Xq,
    float* Xs) {
    for (int32_t m = 0; m < M; ++m) {
        const float* row = X + static_cast<size_t>(m) * K;
        float max_abs = 0.0f;
        for (int32_t k = 0; k < K; ++k) {
            float a = std::fabs(row[k]);
            if (a > max_abs) max_abs = a;
        }
        const float scale = (max_abs > 0.0f) ? (max_abs / 127.0f) : 1.0f;
        const float inv = (max_abs > 0.0f) ? (127.0f / max_abs) : 0.0f;
        Xs[m] = scale;
        int8_t* dst = Xq + static_cast<size_t>(m) * K;
        for (int32_t k = 0; k < K; ++k) {
            int32_t q = static_cast<int32_t>(std::lrintf(row[k] * inv));
            if (q > 127) q = 127;
            else if (q < -127) q = -127;
            dst[k] = static_cast<int8_t>(q);
        }
    }
}
#endif

}  // namespace

const char* active_isa_name() {
    switch (active_isa()) {
        case IsaLevel::Arm64I8mm: return "arm64-i8mm";
        case IsaLevel::Arm64DotProd: return "arm64-dotprod";
        case IsaLevel::Arm64Neon: return "arm64-neon";
        case IsaLevel::Scalar: return "scalar";
    }
    return "scalar";
}

void linear_fp32_scalar(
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
        for (int32_t n = 0; n < N; ++n) {
            const float* wrow = W + static_cast<size_t>(n) * K;
            float acc0 = 0.0f, acc1 = 0.0f, acc2 = 0.0f, acc3 = 0.0f;
            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                acc0 += xrow[k] * wrow[k];
                acc1 += xrow[k + 1] * wrow[k + 1];
                acc2 += xrow[k + 2] * wrow[k + 2];
                acc3 += xrow[k + 3] * wrow[k + 3];
            }
            float sum = (acc0 + acc1) + (acc2 + acc3);
            for (; k < K; ++k) sum += xrow[k] * wrow[k];
            if (bias != nullptr) sum += bias[n];
            yrow[n] = sum;
        }
    }
}

void linear_q8_scalar(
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
        for (int32_t n = 0; n < N; ++n) {
            const int8_t* wrow = Wq + static_cast<size_t>(n) * K;
            int32_t acc0 = 0, acc1 = 0, acc2 = 0, acc3 = 0;
            int32_t k = 0;
            for (; k + 4 <= K; k += 4) {
                acc0 += static_cast<int32_t>(xrow[k]) * static_cast<int32_t>(wrow[k]);
                acc1 += static_cast<int32_t>(xrow[k + 1]) * static_cast<int32_t>(wrow[k + 1]);
                acc2 += static_cast<int32_t>(xrow[k + 2]) * static_cast<int32_t>(wrow[k + 2]);
                acc3 += static_cast<int32_t>(xrow[k + 3]) * static_cast<int32_t>(wrow[k + 3]);
            }
            int32_t sum = (acc0 + acc1) + (acc2 + acc3);
            for (; k < K; ++k) {
                sum += static_cast<int32_t>(xrow[k]) * static_cast<int32_t>(wrow[k]);
            }
            float val = static_cast<float>(sum) * xs * Ws[n];
            if (bias != nullptr) val += bias[n];
            yrow[n] = val;
        }
    }
}

void linear_fp32(
    const float* X,
    int32_t M,
    int32_t K,
    const float* W,
    const float* bias,
    float* Y,
    int32_t N) {
#if defined(__aarch64__)
    linear_fp32_neon(X, M, K, W, bias, Y, N);
#else
    linear_fp32_scalar(X, M, K, W, bias, Y, N);
#endif
}

void linear_q8(
    const float* X,
    int32_t M,
    int32_t K,
    const int8_t* W_q8,
    const float* W_scales,
    const float* bias,
    float* Y,
    int32_t N,
    int8_t* xq_buf,
    float* xs_buf) {
#if defined(__aarch64__)
    quantize_rows_sym_i8_neon(X, M, K, xq_buf, xs_buf);
    switch (active_isa()) {
        case IsaLevel::Arm64I8mm:
            linear_q8_i8mm(xq_buf, xs_buf, M, K, W_q8, W_scales, bias, Y, N);
            return;
        case IsaLevel::Arm64DotProd:
            linear_q8_dotprod(xq_buf, xs_buf, M, K, W_q8, W_scales, bias, Y, N);
            return;
        case IsaLevel::Arm64Neon:
            linear_q8_neon(xq_buf, xs_buf, M, K, W_q8, W_scales, bias, Y, N);
            return;
        case IsaLevel::Scalar:
            break;
    }
#else
    quantize_rows_sym_i8(X, M, K, xq_buf, xs_buf);
#endif
    linear_q8_scalar(xq_buf, xs_buf, M, K, W_q8, W_scales, bias, Y, N);
}

}  // namespace verdandi
