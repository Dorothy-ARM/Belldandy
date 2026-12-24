#ifndef VERDANDI_GEMM_H_
#define VERDANDI_GEMM_H_

#include <cstdint>

namespace verdandi {

/** Runtime-selected ISA name (never uses SME or SME2). */
const char* active_isa_name();

/**
 * Row-major FP32 linear projection:
 *   Y[m, n] = sum_{k=0}^{K-1} X[m, k] * W[n, k] + (bias ? bias[n] : 0)
 * where X is [M, K], W is [N, K], Y is [M, N].
 */
void linear_fp32(
    const float* X,
    int32_t M,
    int32_t K,
    const float* W,
    const float* bias,
    float* Y,
    int32_t N);

/**
 * Dynamic-quantized row-major Q8 linear projection:
 *   X[M, K] (FP32) is symmetrically quantized per row into `xq_buf[M * K]` + `xs_buf[M]`,
 *   then multiplied against pre-quantized row-major `W_q8[N, K]` (int8) with `W_scales[N]`.
 */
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
    float* xs_buf);

// Internal per-ISA kernels compiled in separate translation units to guarantee
// zero accidental DotProd/I8MM/SME instruction leakage into base arm64 code.
void linear_fp32_scalar(const float* X, int32_t M, int32_t K, const float* W, const float* bias, float* Y, int32_t N);
void linear_q8_scalar(
    const int8_t* Xq, const float* Xs, int32_t M, int32_t K,
    const int8_t* Wq, const float* Ws, const float* bias, float* Y, int32_t N);

#if defined(__aarch64__)
void quantize_rows_sym_i8_neon(const float* X, int32_t M, int32_t K, int8_t* Xq, float* Xs);
void linear_fp32_neon(const float* X, int32_t M, int32_t K, const float* W, const float* bias, float* Y, int32_t N);
void linear_q8_neon(
    const int8_t* Xq, const float* Xs, int32_t M, int32_t K,
    const int8_t* Wq, const float* Ws, const float* bias, float* Y, int32_t N);
void linear_q8_dotprod(
    const int8_t* Xq, const float* Xs, int32_t M, int32_t K,
    const int8_t* Wq, const float* Ws, const float* bias, float* Y, int32_t N);
void linear_q8_i8mm(
    const int8_t* Xq, const float* Xs, int32_t M, int32_t K,
    const int8_t* Wq, const float* Ws, const float* bias, float* Y, int32_t N);
#endif

}  // namespace verdandi

#endif  // VERDANDI_GEMM_H_
