#include "fbank.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace verdandi {

namespace {

constexpr double kPi = 3.14159265358979323846;

struct FbankTables {
    float povey[kFrameLength];
    int32_t bit_rev[kFftSize];
    double cos_twiddle[kFftSize / 2];
    double sin_twiddle[kFftSize / 2];
    int32_t mel_first[kNumMelBins];
    int32_t mel_count[kNumMelBins];
    std::vector<float> mel_weights;
    int32_t mel_offset[kNumMelBins];

    FbankTables() {
        for (int i = 0; i < kFrameLength; ++i) {
            double hann = 0.5 - 0.5 * std::cos(2.0 * kPi * i / (kFrameLength - 1));
            povey[i] = static_cast<float>(std::pow(hann, 0.85));
        }
        int log_n = 0;
        while ((1 << log_n) < kFftSize) ++log_n;
        for (int i = 0; i < kFftSize; ++i) {
            int rev = 0;
            for (int b = 0; b < log_n; ++b) {
                rev = (rev << 1) | ((i >> b) & 1);
            }
            bit_rev[i] = rev;
        }
        for (int k = 0; k < kFftSize / 2; ++k) {
            double ang = -2.0 * kPi * k / kFftSize;
            cos_twiddle[k] = std::cos(ang);
            sin_twiddle[k] = std::sin(ang);
        }

        auto hz_to_mel = [](double hz) { return 1127.0 * std::log(1.0 + hz / 700.0); };
        const int num_bins = kFftSize / 2;
        const double bin_width = static_cast<double>(kSampleRate) / kFftSize;
        const double mel_low = hz_to_mel(20.0);
        const double mel_high = hz_to_mel(8000.0);
        const double mel_delta = (mel_high - mel_low) / (kNumMelBins + 1);

        for (int b = 0; b < kNumMelBins; ++b) {
            double left = mel_low + b * mel_delta;
            double center = mel_low + (b + 1) * mel_delta;
            double right = mel_low + (b + 2) * mel_delta;
            int first = -1;
            int last = -1;
            std::vector<float> tmp;
            for (int k = 0; k < num_bins; ++k) {
                double m = hz_to_mel(k * bin_width);
                double up = (m - left) / (center - left);
                double down = (right - m) / (right - center);
                double w = std::min(up, down);
                if (w > 0.0) {
                    if (first < 0) first = k;
                    last = k;
                }
            }
            mel_offset[b] = static_cast<int32_t>(mel_weights.size());
            if (first < 0) {
                mel_first[b] = 0;
                mel_count[b] = 0;
            } else {
                mel_first[b] = first;
                mel_count[b] = last - first + 1;
                for (int k = first; k <= last; ++k) {
                    double m = hz_to_mel(k * bin_width);
                    double up = (m - left) / (center - left);
                    double down = (right - m) / (right - center);
                    double w = std::max(0.0, std::min(up, down));
                    mel_weights.push_back(static_cast<float>(w));
                }
            }
        }
    }
};

const FbankTables& get_tables() {
    static const FbankTables tables;
    return tables;
}

void fft_512(double* re, double* im, const FbankTables& tbl) {
    for (int i = 0; i < kFftSize; ++i) {
        int j = tbl.bit_rev[i];
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int len = 2; len <= kFftSize; len <<= 1) {
        int half = len >> 1;
        int step = kFftSize / len;
        for (int start = 0; start < kFftSize; start += len) {
            for (int k = 0; k < half; ++k) {
                double wr = tbl.cos_twiddle[k * step];
                double wi = tbl.sin_twiddle[k * step];
                int u = start + k;
                int v = u + half;
                double tr = wr * re[v] - wi * im[v];
                double ti = wr * im[v] + wi * re[v];
                re[v] = re[u] - tr;
                im[v] = im[u] - ti;
                re[u] += tr;
                im[u] += ti;
            }
        }
    }
}

}  // namespace

int32_t compute_kaldi_fbank(
    const float* pcm,
    int32_t num_samples,
    float* out_fbank,
    int32_t max_frames) {
    if (num_samples < kFrameLength) return 0;
    const int32_t num_frames = 1 + (num_samples - kFrameLength) / kFrameShift;
    if (out_fbank == nullptr) return num_frames;
    if (max_frames < num_frames || pcm == nullptr) return -1;

    const FbankTables& tbl = get_tables();
    float frame[kFrameLength];
    double re[kFftSize];
    double im[kFftSize];
    float power[kFftSize / 2];

    for (int32_t f = 0; f < num_frames; ++f) {
        const float* src = pcm + static_cast<size_t>(f) * kFrameShift;
        float mean = 0.0f;
        for (int i = 0; i < kFrameLength; ++i) {
            const float sample = std::isfinite(src[i]) ? src[i] : 0.0f;
            frame[i] = sample;
            mean += sample;
        }
        mean /= static_cast<float>(kFrameLength);

        for (int i = 0; i < kFrameLength; ++i) {
            frame[i] -= mean;
        }
        // Pre-emphasis 0.97 backwards in-place
        for (int i = kFrameLength - 1; i > 0; --i) {
            frame[i] -= 0.97f * frame[i - 1];
        }
        frame[0] *= 0.03f;

        for (int i = 0; i < kFrameLength; ++i) {
            re[i] = static_cast<double>(frame[i] * tbl.povey[i]);
            im[i] = 0.0;
        }
        for (int i = kFrameLength; i < kFftSize; ++i) {
            re[i] = 0.0;
            im[i] = 0.0;
        }

        fft_512(re, im, tbl);

        for (int k = 0; k < kFftSize / 2; ++k) {
            power[k] = static_cast<float>(re[k] * re[k] + im[k] * im[k]);
        }

        float* dst = out_fbank + static_cast<size_t>(f) * kNumMelBins;
        for (int b = 0; b < kNumMelBins; ++b) {
            const int first = tbl.mel_first[b];
            const int count = tbl.mel_count[b];
            const float* w = tbl.mel_weights.data() + tbl.mel_offset[b];
            float sum = 0.0f;
            for (int k = 0; k < count; ++k) {
                sum += power[first + k] * w[k];
            }
            const float safe_sum = std::isfinite(sum) ? std::max(sum, 1.1920929e-7f) : 1.1920929e-7f;
            dst[b] = std::log(safe_sum);
        }
    }
    return num_frames;
}

}  // namespace verdandi
