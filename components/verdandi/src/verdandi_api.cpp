#include "verdandi.h"

#include <cstdio>
#include <cstring>
#include <exception>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#include "ctc_align.h"
#include "fbank.h"
#include "kernels/gemm.h"
#include "pack.h"
#include "zipformer2.h"

struct verdandi_handle {
    verdandi::PackFile pack;
    verdandi::Zipformer2Model model;

    std::mutex ws_mutex;
    std::vector<std::unique_ptr<verdandi::ZipformerWorkspace>> free_ws;

    std::unique_ptr<verdandi::ZipformerWorkspace> acquire_ws() {
        {
            std::lock_guard<std::mutex> lock(ws_mutex);
            if (!free_ws.empty()) {
                auto ws = std::move(free_ws.back());
                free_ws.pop_back();
                return ws;
            }
        }
        // Allocate and reserve workspace outside ws_mutex so concurrent workers never serialize on page faults.
        auto ws = std::make_unique<verdandi::ZipformerWorkspace>();
        ws->reserve_default();
        return ws;
    }

    void release_ws(std::unique_ptr<verdandi::ZipformerWorkspace> ws) noexcept {
        try {
            // Do not retain abnormally oversized workspaces (> 28 MiB) in the pool so 6-worker
            // Fast concurrency stays strictly inside the 200 MB memory budget.
            constexpr size_t kMaxPooledWorkspaceBytes = 28U * 1024U * 1024U;
            if (!ws || ws->reserved_bytes() > kMaxPooledWorkspaceBytes) {
                return;
            }
            std::lock_guard<std::mutex> lock(ws_mutex);
            if (free_ws.size() < 6) {
                free_ws.push_back(std::move(ws));
            }
        } catch (...) {
            // Best-effort pool return; ws will be destroyed cleanly if mutex/push fails.
        }
    }
};

namespace {

// Fixed-size thread-local buffer guarantees error reporting never allocates (safe even on std::bad_alloc).
thread_local char g_last_error[256] = {0};

void set_error_noalloc(const char* msg) noexcept {
    if (msg == nullptr) {
        g_last_error[0] = '\0';
        return;
    }
    std::snprintf(g_last_error, sizeof(g_last_error), "%s", msg);
}

void clear_error() noexcept {
    g_last_error[0] = '\0';
}

}  // namespace

extern "C" {

const char* verdandi_isa_name(void) {
    return verdandi::active_isa_name();
}

const char* verdandi_error(void) {
    return g_last_error;
}

verdandi_handle* verdandi_create(const char* pack_path) {
    clear_error();
    if (pack_path == nullptr || pack_path[0] == '\0') {
        set_error_noalloc("pack_path is null or empty");
        return nullptr;
    }
    try {
        auto handle = std::make_unique<verdandi_handle>();
        std::string err;
        if (!handle->pack.open(pack_path, err)) {
            set_error_noalloc(err.c_str());
            return nullptr;
        }
        if (!handle->model.init(handle->pack, err)) {
            set_error_noalloc(err.c_str());
            return nullptr;
        }
        return handle.release();
    } catch (const std::bad_alloc&) {
        set_error_noalloc("Out of memory loading Verdandi pack");
        return nullptr;
    } catch (const std::exception& ex) {
        set_error_noalloc(ex.what());
        return nullptr;
    } catch (...) {
        set_error_noalloc("Unknown native error loading Verdandi pack");
        return nullptr;
    }
}

void verdandi_destroy(verdandi_handle* handle) {
    delete handle;
}

int32_t verdandi_vocab_size(const verdandi_handle* handle) {
    if (!handle) return 0;
    return handle->model.vocab_size();
}

const char* verdandi_token(const verdandi_handle* handle, int32_t token_id) {
    if (!handle || token_id < 0 || static_cast<size_t>(token_id) >= handle->pack.vocab().size()) {
        return "";
    }
    return handle->pack.vocab()[static_cast<size_t>(token_id)].c_str();
}

int32_t verdandi_is_quantized(const verdandi_handle* handle) {
    if (!handle) return 0;
    return handle->pack.is_quantized() ? 1 : 0;
}

int32_t verdandi_compute_fbank(
    const float* pcm,
    int32_t num_samples,
    float* out_fbank,
    int32_t max_frames) {
    clear_error();
    try {
        int32_t res = verdandi::compute_kaldi_fbank(pcm, num_samples, out_fbank, max_frames);
        if (res < 0) set_error_noalloc("Invalid arguments or insufficient out_fbank capacity");
        return res;
    } catch (const std::bad_alloc&) {
        set_error_noalloc("Out of memory computing Fbank");
        return -1;
    } catch (const std::exception& ex) {
        set_error_noalloc(ex.what());
        return -1;
    } catch (...) {
        set_error_noalloc("Unknown native error computing Fbank");
        return -1;
    }
}

int32_t verdandi_output_frames(int32_t num_fbank_frames) {
    return verdandi::Zipformer2Model::output_frames(num_fbank_frames);
}

int32_t verdandi_encode_fbank(
    const verdandi_handle* handle,
    const float* fbank,
    int32_t num_frames,
    float* out_log_probs,
    int32_t max_out_frames) {
    clear_error();
    if (!handle || !fbank || num_frames < 0) {
        set_error_noalloc("Invalid arguments to verdandi_encode_fbank");
        return -1;
    }
    try {
        auto* mut_handle = const_cast<verdandi_handle*>(handle);
        auto ws = mut_handle->acquire_ws();
        int32_t t_out = handle->model.forward(fbank, num_frames, out_log_probs, max_out_frames, *ws);
        mut_handle->release_ws(std::move(ws));
        if (t_out < 0) set_error_noalloc("Insufficient out_log_probs capacity or internal encoder error");
        return t_out;
    } catch (const std::bad_alloc&) {
        set_error_noalloc("Out of memory during Verdandi encode");
        return -1;
    } catch (const std::exception& ex) {
        set_error_noalloc(ex.what());
        return -1;
    } catch (...) {
        set_error_noalloc("Unknown native error during Verdandi encode");
        return -1;
    }
}

int32_t verdandi_encode_pcm(
    const verdandi_handle* handle,
    const float* pcm,
    int32_t num_samples,
    float* out_log_probs,
    int32_t max_out_frames) {
    clear_error();
    if (!handle || !pcm || num_samples < 0) {
        set_error_noalloc("Invalid arguments to verdandi_encode_pcm");
        return -1;
    }
    try {
        const int32_t n_frames = verdandi::compute_kaldi_fbank(pcm, num_samples, nullptr, 0);
        if (n_frames < 9) return 0;
        const int32_t expected_out = verdandi::Zipformer2Model::output_frames(n_frames);
        if (out_log_probs == nullptr || max_out_frames < expected_out) {
            set_error_noalloc("Insufficient out_log_probs capacity");
            return -1;
        }
        auto* mut_handle = const_cast<verdandi_handle*>(handle);
        auto ws = mut_handle->acquire_ws();
        ws->buf_fbank.resize(static_cast<size_t>(n_frames) * verdandi::kNumMelBins);
        if (verdandi::compute_kaldi_fbank(pcm, num_samples, ws->buf_fbank.data(), n_frames) != n_frames) {
            mut_handle->release_ws(std::move(ws));
            set_error_noalloc("Failed to compute Kaldi Fbank");
            return -1;
        }
        int32_t t_out = handle->model.forward(ws->buf_fbank.data(), n_frames, out_log_probs, max_out_frames, *ws);
        mut_handle->release_ws(std::move(ws));
        if (t_out < 0) set_error_noalloc("Insufficient out_log_probs capacity or internal encoder error");
        return t_out;
    } catch (const std::bad_alloc&) {
        set_error_noalloc("Out of memory during Verdandi PCM encode");
        return -1;
    } catch (const std::exception& ex) {
        set_error_noalloc(ex.what());
        return -1;
    } catch (...) {
        set_error_noalloc("Unknown native error during Verdandi PCM encode");
        return -1;
    }
}

int32_t verdandi_ctc_force_align(
    const float* log_probs,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr) {
    clear_error();
    try {
        return verdandi::ctc_force_align_fp32(
            log_probs, num_frames, vocab_size, tokens, num_tokens, blank_id,
            out_start_frame, out_end_frame, out_llr);
    } catch (const std::bad_alloc&) {
        set_error_noalloc("Out of memory during CTC forced alignment");
        return -1;
    } catch (const std::exception& ex) {
        set_error_noalloc(ex.what());
        return -1;
    } catch (...) {
        set_error_noalloc("Unknown native error during CTC forced alignment");
        return -1;
    }
}

int32_t verdandi_ctc_force_align_u8(
    const uint8_t* neg_log_probs_u8,
    float quant_scale,
    int32_t num_frames,
    int32_t vocab_size,
    const int32_t* tokens,
    int32_t num_tokens,
    int32_t blank_id,
    int32_t* out_start_frame,
    int32_t* out_end_frame,
    float* out_llr) {
    clear_error();
    try {
        return verdandi::ctc_force_align_u8(
            neg_log_probs_u8, quant_scale, num_frames, vocab_size, tokens, num_tokens, blank_id,
            out_start_frame, out_end_frame, out_llr);
    } catch (const std::bad_alloc&) {
        set_error_noalloc("Out of memory during CTC u8 forced alignment");
        return -1;
    } catch (const std::exception& ex) {
        set_error_noalloc(ex.what());
        return -1;
    } catch (...) {
        set_error_noalloc("Unknown native error during CTC u8 forced alignment");
        return -1;
    }
}

}  // extern "C"
