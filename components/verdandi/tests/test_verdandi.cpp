#include "verdandi.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <string>
#include <thread>
#include <vector>

namespace {

struct GoldenFixture {
    uint32_t num_samples = 0;
    uint32_t num_fbank = 0;
    uint32_t t_out = 0;
    uint32_t vocab = 0;
    std::vector<float> pcm;
    std::vector<float> fbank;
    std::vector<float> log_probs;
};

bool load_golden(const std::string& path, GoldenFixture& out) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    char magic[4] = {};
    f.read(magic, 4);
    if (std::memcmp(magic, "VGDF", 4) != 0) return false;
    f.read(reinterpret_cast<char*>(&out.num_samples), 4);
    f.read(reinterpret_cast<char*>(&out.num_fbank), 4);
    f.read(reinterpret_cast<char*>(&out.t_out), 4);
    f.read(reinterpret_cast<char*>(&out.vocab), 4);
    out.pcm.resize(out.num_samples);
    out.fbank.resize(static_cast<size_t>(out.num_fbank) * 80);
    out.log_probs.resize(static_cast<size_t>(out.t_out) * out.vocab);
    f.read(reinterpret_cast<char*>(out.pcm.data()), static_cast<std::streamsize>(out.pcm.size() * sizeof(float)));
    f.read(reinterpret_cast<char*>(out.fbank.data()), static_cast<std::streamsize>(out.fbank.size() * sizeof(float)));
    f.read(reinterpret_cast<char*>(out.log_probs.data()), static_cast<std::streamsize>(out.log_probs.size() * sizeof(float)));
    return f.good();
}

std::string greedy_decode(const verdandi_handle* h, const float* lp, int32_t T, int32_t V) {
    std::string out;
    int32_t prev = -1;
    for (int32_t t = 0; t < T; ++t) {
        const float* row = lp + static_cast<size_t>(t) * V;
        int32_t best = 0;
        for (int32_t v = 1; v < V; ++v) {
            if (row[v] > row[best]) best = v;
        }
        if (best != 0 && best != prev) {
            const char* tok = verdandi_token(h, best);
            if (std::strcmp(tok, "▁") == 0) out.push_back(' ');
            else out += tok;
        }
        prev = best;
    }
    return out;
}

double cosine_sim(const std::vector<float>& a, const std::vector<float>& b) {
    double dot = 0.0, na = 0.0, nb = 0.0;
    for (size_t i = 0; i < a.size(); ++i) {
        dot += static_cast<double>(a[i]) * static_cast<double>(b[i]);
        na += static_cast<double>(a[i]) * static_cast<double>(a[i]);
        nb += static_cast<double>(b[i]) * static_cast<double>(b[i]);
    }
    return dot / (std::sqrt(na) * std::sqrt(nb) + 1e-18);
}

float max_abs_diff(const std::vector<float>& a, const std::vector<float>& b) {
    if (a.size() != b.size()) return std::numeric_limits<float>::infinity();
    float mx = 0.0f;
    for (size_t i = 0; i < a.size(); ++i) {
        if (!std::isfinite(a[i]) || !std::isfinite(b[i])) {
            return std::numeric_limits<float>::infinity();
        }
        float d = std::fabs(a[i] - b[i]);
        if (d > mx) mx = d;
    }
    return mx;
}

std::vector<int32_t> encode_text(const verdandi_handle* h, const std::string& text) {
    int32_t V = verdandi_vocab_size(h);
    std::vector<int32_t> toks;
    for (char ch : text) {
        char lo = (ch >= 'A' && ch <= 'Z') ? static_cast<char>(ch - 'A' + 'a') : ch;
        std::string needle = (lo == ' ') ? "▁" : std::string(1, lo);
        for (int32_t v = 1; v < V; ++v) {
            if (needle == verdandi_token(h, v)) {
                toks.push_back(v);
                break;
            }
        }
    }
    return toks;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 4) {
        std::fprintf(stderr, "Usage: %s <golden_fixture.bin> <fp32.pack> <q8.pack>\n", argv[0]);
        return 2;
    }

    std::printf("Verdandi active ISA: %s\n", verdandi_isa_name());

    GoldenFixture g;
    if (!load_golden(argv[1], g)) {
        std::fprintf(stderr, "Failed to load golden fixture: %s\n", argv[1]);
        return 1;
    }
    std::printf("Loaded golden fixture: samples=%u, fbank=(%u, 80), log_probs=(%u, %u)\n",
                g.num_samples, g.num_fbank, g.t_out, g.vocab);

    // 1. Cold-start concurrent verdandi_create / verdandi_destroy BEFORE any single-thread create
    //    so all 4 threads race on first-time static CRC32 table initialization simultaneously.
    {
        constexpr int kThreads = 4;
        std::atomic<int> ready{0};
        std::atomic<bool> go{false};
        std::vector<int32_t> vocab_sizes(kThreads, -1);
        std::vector<std::thread> loaders;
        loaders.reserve(kThreads);
        for (int i = 0; i < kThreads; ++i) {
            loaders.emplace_back([&, i]() {
                ready.fetch_add(1, std::memory_order_acq_rel);
                while (!go.load(std::memory_order_acquire)) {
                    std::this_thread::yield();
                }
                verdandi_handle* h = verdandi_create(argv[3]);
                if (h != nullptr) {
                    vocab_sizes[i] = verdandi_vocab_size(h);
                    verdandi_destroy(h);
                }
            });
        }
        while (ready.load(std::memory_order_acquire) < kThreads) {
            std::this_thread::yield();
        }
        go.store(true, std::memory_order_release);
        for (auto& th : loaders) th.join();
        for (int i = 0; i < kThreads; ++i) {
            if (vocab_sizes[i] != static_cast<int32_t>(g.vocab)) {
                std::fprintf(stderr, "FAIL: cold-start concurrent verdandi_create thread %d got vocab=%d\n", i, vocab_sizes[i]);
                return 1;
            }
        }
        std::printf("[1/7] Cold-start concurrent create/destroy across %d threads: OK\n", kThreads);
    }

    // 2. Verify Kaldi Fbank parity
    int32_t nf = verdandi_compute_fbank(g.pcm.data(), static_cast<int32_t>(g.num_samples), nullptr, 0);
    if (nf != static_cast<int32_t>(g.num_fbank)) {
        std::fprintf(stderr, "FAIL: fbank frames mismatch: got %d expected %u\n", nf, g.num_fbank);
        return 1;
    }
    std::vector<float> fbank(static_cast<size_t>(nf) * 80);
    verdandi_compute_fbank(g.pcm.data(), static_cast<int32_t>(g.num_samples), fbank.data(), nf);
    float fbank_err = max_abs_diff(fbank, g.fbank);
    std::printf("[2/7] Kaldi Fbank max_abs_err = %.3e\n", fbank_err);
    if (fbank_err > 1e-4f) {
        std::fprintf(stderr, "FAIL: fbank max_abs_err too high: %.3e\n", fbank_err);
        return 1;
    }

    // 3. Verify FP32 pack bit-accuracy against ONNX Runtime FP32
    verdandi_handle* h_fp32 = verdandi_create(argv[2]);
    if (!h_fp32) {
        std::fprintf(stderr, "FAIL: verdandi_create(fp32) failed: %s\n", verdandi_error());
        return 1;
    }
    std::string ref_text = greedy_decode(h_fp32, g.log_probs.data(), static_cast<int32_t>(g.t_out), static_cast<int32_t>(g.vocab));

    std::vector<float> lp_fp32(static_cast<size_t>(g.t_out) * g.vocab);
    auto t0 = std::chrono::steady_clock::now();
    int32_t t_out_fp32 = verdandi_encode_fbank(h_fp32, g.fbank.data(), static_cast<int32_t>(g.num_fbank), lp_fp32.data(), static_cast<int32_t>(g.t_out));
    auto t1 = std::chrono::steady_clock::now();
    double ms_fp32 = std::chrono::duration<double, std::milli>(t1 - t0).count();
    if (t_out_fp32 != static_cast<int32_t>(g.t_out)) {
        std::fprintf(stderr, "FAIL: fp32 t_out=%d expected %u (%s)\n", t_out_fp32, g.t_out, verdandi_error());
        return 1;
    }
    double cos_fp32 = cosine_sim(lp_fp32, g.log_probs);
    float err_fp32 = max_abs_diff(lp_fp32, g.log_probs);
    std::string text_fp32 = greedy_decode(h_fp32, lp_fp32.data(), t_out_fp32, static_cast<int32_t>(g.vocab));
    std::printf("[3/7] FP32 Pack: cos=%.7f max_err=%.3e time=%.1fms (%.1fx RT)\n",
                cos_fp32, err_fp32, ms_fp32, (g.num_samples / 16.0) / ms_fp32);
    std::printf("      ONNX ref text : [%s]\n", ref_text.c_str());
    std::printf("      FP32 C++ text : [%s]\n", text_fp32.c_str());
    if (cos_fp32 < 0.99999 || err_fp32 > 1e-2f || text_fp32 != ref_text) {
        std::fprintf(stderr, "FAIL: FP32 parity check failed!\n");
        return 1;
    }
    verdandi_destroy(h_fp32);

    // 4. Verify Q8 pack parity & speed (fresh buffer for timed run, explicit quantized & finite checks)
    verdandi_handle* h_q8 = verdandi_create(argv[3]);
    if (!h_q8) {
        std::fprintf(stderr, "FAIL: verdandi_create(q8) failed: %s\n", verdandi_error());
        return 1;
    }
    if (verdandi_is_quantized(h_q8) != 1) {
        std::fprintf(stderr, "FAIL: expected quantized=1 for q8 pack\n");
        return 1;
    }
    std::vector<float> lp_q8_warm(static_cast<size_t>(g.t_out) * g.vocab);
    int32_t t_warm = verdandi_encode_pcm(h_q8, g.pcm.data(), static_cast<int32_t>(g.num_samples), lp_q8_warm.data(), static_cast<int32_t>(g.t_out));
    if (t_warm != static_cast<int32_t>(g.t_out)) {
        std::fprintf(stderr, "FAIL: q8 warmup t_out=%d expected %u (%s)\n", t_warm, g.t_out, verdandi_error());
        return 1;
    }
    std::vector<float> lp_q8(static_cast<size_t>(g.t_out) * g.vocab, 0.0f);
    auto q0 = std::chrono::steady_clock::now();
    int32_t t_out_q8 = verdandi_encode_pcm(h_q8, g.pcm.data(), static_cast<int32_t>(g.num_samples), lp_q8.data(), static_cast<int32_t>(g.t_out));
    auto q1 = std::chrono::steady_clock::now();
    if (t_out_q8 != static_cast<int32_t>(g.t_out)) {
        std::fprintf(stderr, "FAIL: q8 t_out=%d expected %u (%s)\n", t_out_q8, g.t_out, verdandi_error());
        return 1;
    }
    double ms_q8 = std::chrono::duration<double, std::milli>(q1 - q0).count();
    double cos_q8 = cosine_sim(lp_q8, g.log_probs);
    float err_q8 = max_abs_diff(lp_q8, g.log_probs);
    std::string text_q8 = greedy_decode(h_q8, lp_q8.data(), t_out_q8, static_cast<int32_t>(g.vocab));
    std::printf("[4/7] Q8   Pack: cos=%.7f max_err=%.3e time=%.1fms (%.1fx RT, quantized=%d)\n",
                cos_q8, err_q8, ms_q8, (g.num_samples / 16.0) / ms_q8, verdandi_is_quantized(h_q8));
    std::printf("      Q8   C++ text : [%s]\n", text_q8.c_str());
    if (!std::isfinite(err_q8) || cos_q8 < 0.995 || text_q8 != ref_text) {
        std::fprintf(stderr, "FAIL: Q8 parity check failed (cos=%.7f err=%.3e)\n", cos_q8, err_q8);
        return 1;
    }

    // 5. Verify CTC Viterbi Forced Alignment (FP32 and U8 quantized cache)
    std::vector<int32_t> true_toks = encode_text(h_q8, " section zero of the wonderful wizard of oz");
    std::vector<int32_t> wrong_toks = encode_text(h_q8, " harry potter and the philosophers stone");
    if (true_toks.size() < 30 || wrong_toks.size() < 30) {
        std::fprintf(stderr, "FAIL: encode_text produced too few tokens (%zu, %zu)\n", true_toks.size(), wrong_toks.size());
        return 1;
    }
    std::vector<int32_t> st_f(true_toks.size()), en_f(true_toks.size());
    std::vector<float> llr_f(true_toks.size());
    int32_t ok_f = verdandi_ctc_force_align(
        lp_q8.data(), t_out_q8, static_cast<int32_t>(g.vocab),
        true_toks.data(), static_cast<int32_t>(true_toks.size()), 0,
        st_f.data(), en_f.data(), llr_f.data());
    if (ok_f != 1) {
        std::fprintf(stderr, "FAIL: verdandi_ctc_force_align returned %d\n", ok_f);
        return 1;
    }

    std::vector<uint8_t> lp_u8(lp_q8.size());
    for (size_t i = 0; i < lp_q8.size(); ++i) {
        float q = std::round(-lp_q8[i] * 16.0f);
        if (q < 0.0f) q = 0.0f;
        if (q > 255.0f) q = 255.0f;
        lp_u8[i] = static_cast<uint8_t>(q);
    }
    std::vector<int32_t> st_u(true_toks.size()), en_u(true_toks.size());
    std::vector<float> llr_u(true_toks.size());
    int32_t ok_u = verdandi_ctc_force_align_u8(
        lp_u8.data(), 16.0f, t_out_q8, static_cast<int32_t>(g.vocab),
        true_toks.data(), static_cast<int32_t>(true_toks.size()), 0,
        st_u.data(), en_u.data(), llr_u.data());

    std::vector<int32_t> st_w(wrong_toks.size()), en_w(wrong_toks.size());
    std::vector<float> llr_w(wrong_toks.size());
    verdandi_ctc_force_align_u8(
        lp_u8.data(), 16.0f, t_out_q8, static_cast<int32_t>(g.vocab),
        wrong_toks.data(), static_cast<int32_t>(wrong_toks.size()), 0,
        st_w.data(), en_w.data(), llr_w.data());

    double mean_true_f = 0.0, mean_true_u = 0.0, mean_wrong = 0.0;
    for (float v : llr_f) mean_true_f += v;
    for (float v : llr_u) mean_true_u += v;
    for (float v : llr_w) mean_wrong += v;
    mean_true_f /= llr_f.size();
    mean_true_u /= llr_u.size();
    mean_wrong /= llr_w.size();
    std::printf("[5/7] CTC Forced Align: ok_u8=%d, true_LLR(fp32)=%.3f, true_LLR(u8)=%.3f, wrong_book_LLR=%.3f, span=[%d..%d]\n",
                ok_u, mean_true_f, mean_true_u, mean_wrong, st_u.front(), en_u.back());
    if (ok_u != 1 || mean_true_u < -0.5 || mean_wrong > -3.0) {
        std::fprintf(stderr, "FAIL: CTC alignment discrimination failed!\n");
        return 1;
    }

    // Verify negative/invalid arguments are safely rejected before allocation
    if (verdandi_ctc_force_align(lp_q8.data(), -1, 31, true_toks.data(), 1, 0, st_f.data(), en_f.data(), llr_f.data()) != -1 ||
        verdandi_ctc_force_align_u8(lp_u8.data(), 16.0f, 10, 0, true_toks.data(), 1, 0, st_u.data(), en_u.data(), llr_u.data()) != -1) {
        std::fprintf(stderr, "FAIL: invalid CTC arguments were not rejected with -1\n");
        return 1;
    }

    // 6. Thread-safety check (2 worker threads concurrently sharing one handle; both must match single-thread baseline)
    std::vector<float> lp_t1(lp_q8.size(), 0.0f), lp_t2(lp_q8.size(), 0.0f);
    int32_t ret_t1 = -99, ret_t2 = -99;
    std::thread th1([&]() {
        ret_t1 = verdandi_encode_pcm(h_q8, g.pcm.data(), static_cast<int32_t>(g.num_samples), lp_t1.data(), static_cast<int32_t>(g.t_out));
    });
    std::thread th2([&]() {
        ret_t2 = verdandi_encode_pcm(h_q8, g.pcm.data(), static_cast<int32_t>(g.num_samples), lp_t2.data(), static_cast<int32_t>(g.t_out));
    });
    th1.join();
    th2.join();
    float diff_mt1 = max_abs_diff(lp_t1, lp_q8);
    float diff_mt2 = max_abs_diff(lp_t2, lp_q8);
    std::printf("[6/7] Multi-thread determinism: ret=(%d,%d) diff=(%.3e, %.3e)\n", ret_t1, ret_t2, diff_mt1, diff_mt2);
    if (ret_t1 != static_cast<int32_t>(g.t_out) || ret_t2 != static_cast<int32_t>(g.t_out) ||
        diff_mt1 != 0.0f || diff_mt2 != 0.0f) {
        std::fprintf(stderr, "FAIL: Multi-thread output mismatch!\n");
        return 1;
    }

    verdandi_destroy(h_q8);

    // 7. Non-finite PCM sanitization and NaN CTC alignment rejection
    {
        verdandi_handle* h_edge = verdandi_create(argv[3]);
        if (!h_edge) {
            std::fprintf(stderr, "FAIL: verdandi_create(edge) failed: %s\n", verdandi_error());
            return 1;
        }
        std::vector<float> bad_pcm(3200, 0.0f);
        bad_pcm[10] = std::numeric_limits<float>::quiet_NaN();
        bad_pcm[250] = std::numeric_limits<float>::infinity();
        bad_pcm[900] = -std::numeric_limits<float>::infinity();
        const int32_t nf_bad = verdandi_compute_fbank(bad_pcm.data(), static_cast<int32_t>(bad_pcm.size()), nullptr, 0);
        const int32_t tout_bad = verdandi_output_frames(nf_bad);
        std::vector<float> lp_bad(static_cast<size_t>(tout_bad) * g.vocab, 0.0f);
        const int32_t actual_bad = verdandi_encode_pcm(
            h_edge, bad_pcm.data(), static_cast<int32_t>(bad_pcm.size()), lp_bad.data(), tout_bad);
        if (actual_bad != tout_bad) {
            std::fprintf(stderr, "FAIL: bad_pcm encode returned %d expected %d\n", actual_bad, tout_bad);
            verdandi_destroy(h_edge);
            return 1;
        }
        for (float v : lp_bad) {
            if (!std::isfinite(v)) {
                std::fprintf(stderr, "FAIL: non-finite log_prob emitted from sanitized PCM\n");
                verdandi_destroy(h_edge);
                return 1;
            }
        }
        verdandi_destroy(h_edge);

        float nan_lp[2] = {0.0f, std::numeric_limits<float>::quiet_NaN()};
        int32_t tok1[1] = {1};
        int32_t s1[1] = {0}, e1[1] = {0};
        float llr1[1] = {0.0f};
        if (verdandi_ctc_force_align(nan_lp, 1, 2, tok1, 1, 0, s1, e1, llr1) != -1) {
            std::fprintf(stderr, "FAIL: NaN log_probs were not rejected by verdandi_ctc_force_align\n");
            return 1;
        }
        std::printf("[7/7] Non-finite PCM sanitization & NaN CTC rejection: OK\n");
    }

    std::printf("ALL 7 VERDANDI HOST TESTS PASSED!\n");
    return 0;
}
