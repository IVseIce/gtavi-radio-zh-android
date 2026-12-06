#include "audfprint_extractor.hpp"

#include <algorithm>
#include <cmath>
#include <functional>

namespace gamesub {

namespace {
constexpr double kPi = 3.1415926535897932384626433832795;
}

AudfprintExtractor::AudfprintExtractor(size_t max_samples, double density) {
    // np.hanning(514)[1:-1]
    for (int i = 0; i < kNfft; ++i) {
        hann_[i] = 0.5 * (1.0 - std::cos(2.0 * kPi * static_cast<double>(i + 1) / static_cast<double>(kNfft + 1)));
    }
    // Precompute twiddle factors for radix-2 FFT
    for (int i = 0; i < kNfft / 2; ++i) {
        const double angle = -2.0 * kPi * static_cast<double>(i) / static_cast<double>(kNfft);
        cos_table_[i] = std::cos(angle);
        sin_table_[i] = std::sin(angle);
    }
    // Precompute Gaussian spread profile: exp(-0.5 * ((k - kBins) / f_sd)^2) for k in [0, 2*kBins]
    for (int k = 0; k <= 2 * kBins; ++k) {
        const double d = static_cast<double>(k - kBins) / kFsd;
        gaussian_[k] = std::exp(-0.5 * d * d);
    }
    set_density(density);

    const size_t max_padded = max_samples + kNfft;
    const size_t max_cols = 1 + (max_padded - kNfft) / kHop;
    padded_.reserve(max_padded);
    sgram_.reserve(kBins * max_cols);
    peaks_.reserve(kBins * max_cols);
    sthresh_.resize(kBins, 0.0);
    col_cands_.reserve(kBins);
    peak_list_.reserve(max_cols * kMaxPksPerFrame);
    peaks_at_col_.resize(max_cols);
}

void AudfprintExtractor::set_density(double density) noexcept {
    a_dec_ = 1.0 - 0.01 * (density * std::sqrt(static_cast<double>(kHop) / 352.8) / 35.0);
}

void AudfprintExtractor::fft512(std::array<double, kNfft>& re, std::array<double, kNfft>& im) const noexcept {
    // Bit-reversal permutation
    for (int i = 1, j = 0; i < kNfft; ++i) {
        int bit = kNfft >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    // Cooley-Tukey butterfly stages
    for (int len = 2; len <= kNfft; len <<= 1) {
        const int half = len >> 1;
        const int step = kNfft / len;
        for (int i = 0; i < kNfft; i += len) {
            for (int j = 0; j < half; ++j) {
                const int tw = j * step;
                const double wr = cos_table_[tw];
                const double wi = sin_table_[tw];
                const int u = i + j;
                const int v = u + half;
                const double tr = re[v] * wr - im[v] * wi;
                const double ti = re[v] * wi + im[v] * wr;
                re[v] = re[u] - tr;
                im[v] = im[u] - ti;
                re[u] += tr;
                im[u] += ti;
            }
        }
    }
}

void AudfprintExtractor::spread_peaks_vec(const double* vec, double* out_thresh) const noexcept {
    std::fill(out_thresh, out_thresh + kBins, 0.0);
    for (int f = 0; f < kBins; ++f) {
        const double v = vec[f];
        const bool is_peak = (f == 0 || v >= vec[f - 1]) && (f + 1 == kBins || vec[f + 1] < v);
        if (is_peak) {
            for (int j = 0; j < kBins; ++j) {
                const double g = v * gaussian_[kBins + j - f];
                if (g > out_thresh[j]) out_thresh[j] = g;
            }
        }
    }
}

void AudfprintExtractor::extract(const float* pcm, size_t count, std::vector<HashTime>& out_hashes) {
    out_hashes.clear();
    if (count < static_cast<size_t>(kNfft)) return;

    bool any_nonzero = false;
    for (size_t i = 0; i < count; ++i) {
        if (pcm[i] != 0.0f) { any_nonzero = true; break; }
    }
    if (!any_nonzero) return;

    // 1. Reflect-pad by n_fft / 2 = 256 on both sides (matching np.pad(..., mode='reflect'))
    constexpr int kPad = kNfft / 2;
    const size_t padded_len = count + 2 * kPad;
    padded_.resize(padded_len);
    for (int i = 0; i < kPad; ++i) {
        const size_t idx = static_cast<size_t>(kPad - i);
        padded_[i] = idx < count ? pcm[idx] : pcm[count - 1];
    }
    std::copy(pcm, pcm + count, padded_.begin() + kPad);
    for (int i = 0; i < kPad; ++i) {
        const ptrdiff_t idx = static_cast<ptrdiff_t>(count) - 2 - i;
        padded_[kPad + count + i] = idx >= 0 ? pcm[idx] : pcm[0];
    }

    const size_t cols = 1 + (padded_len - kNfft) / kHop;
    if (cols == 0) return;

    // Note: sgram uses all 257 rfft bins for global max/mean, then discards Nyquist bin (bin 256)
    constexpr int kRfftBins = kNfft / 2 + 1; // 257
    sgram_.resize(kRfftBins * cols);

    std::array<double, kNfft> re{};
    std::array<double, kNfft> im{};
    double sgram_max = 0.0;

    for (size_t c = 0; c < cols; ++c) {
        const float* frame = &padded_[c * kHop];
        for (int i = 0; i < kNfft; ++i) {
            re[i] = static_cast<double>(frame[i]) * hann_[i];
            im[i] = 0.0;
        }
        fft512(re, im);
        for (int f = 0; f < kRfftBins; ++f) {
            const double mag = std::hypot(re[f], im[f]);
            sgram_[static_cast<size_t>(f) * cols + c] = mag;
            if (mag > sgram_max) sgram_max = mag;
        }
    }

    // 2. Log-magnitude & global mean subtraction (matching landmark.py lines 284-286)
    if (sgram_max > 0.0) {
        const double floor_val = sgram_max / 1e6;
        double sum = 0.0;
        const size_t total = static_cast<size_t>(kRfftBins) * cols;
        for (size_t i = 0; i < total; ++i) {
            const double v = std::log(std::max(sgram_[i], floor_val));
            sgram_[i] = v;
            sum += v;
        }
        const double mean = sum / static_cast<double>(total);
        for (size_t i = 0; i < total; ++i) {
            sgram_[i] -= mean;
        }
    }

    // 3. High-pass filter per bin across time: lfilter([1, -1], [1, -0.98], s_row)
    // Only need bins 0..255 (Nyquist bin 256 is discarded)
    for (int f = 0; f < kBins; ++f) {
        double* row = &sgram_[static_cast<size_t>(f) * cols];
        double prev_x = 0.0;
        double prev_y = 0.0;
        for (size_t c = 0; c < cols; ++c) {
            const double x = row[c];
            const double y = x - prev_x + kHpfPole * prev_y;
            row[c] = y;
            prev_x = x;
            prev_y = y;
        }
    }

    // 4. Forward decaying threshold prune
    // Initial sthresh from max of first min(10, cols) frames
    std::array<double, kBins> init_max{};
    const size_t init_cols = std::min<size_t>(10, cols);
    for (int f = 0; f < kBins; ++f) {
        const double* row = &sgram_[static_cast<size_t>(f) * cols];
        double m = row[0];
        for (size_t c = 1; c < init_cols; ++c) {
            if (row[c] > m) m = row[c];
        }
        init_max[f] = m;
    }
    spread_peaks_vec(init_max.data(), sthresh_.data());

    peaks_.assign(static_cast<size_t>(kBins) * cols, 0);
    for (size_t c = 0; c < cols; ++c) {
        col_cands_.clear();
        for (int f = 0; f < kBins; ++f) {
            const size_t idx = static_cast<size_t>(f) * cols + c;
            const double v = sgram_[idx];
            const bool is_local_max =
                (f == 0 || v >= sgram_[static_cast<size_t>(f - 1) * cols + c]) &&
                (f + 1 == kBins || sgram_[static_cast<size_t>(f + 1) * cols + c] < v);
            if (is_local_max && v > sthresh_[f]) {
                col_cands_.emplace_back(v, f);
            }
        }
        const size_t used = std::min(col_cands_.size(), static_cast<size_t>(kMaxPksPerFrame));
        std::partial_sort(col_cands_.begin(), col_cands_.begin() + used, col_cands_.end(), std::greater<>{});
        for (size_t k = 0; k < used; ++k) {
            const auto [v, f] = col_cands_[k];
            for (int j = 0; j < kBins; ++j) {
                const double g = v * gaussian_[kBins + j - f];
                if (g > sthresh_[j]) sthresh_[j] = g;
            }
            peaks_[static_cast<size_t>(f) * cols + c] = 1;
        }
        for (int f = 0; f < kBins; ++f) {
            sthresh_[f] *= a_dec_;
        }
    }

    // 5. Backward decaying threshold prune
    std::array<double, kBins> last_col{};
    for (int f = 0; f < kBins; ++f) {
        last_col[f] = sgram_[static_cast<size_t>(f) * cols + (cols - 1)];
    }
    spread_peaks_vec(last_col.data(), sthresh_.data());

    for (size_t step = 0; step < cols; ++step) {
        const size_t c = cols - 1 - step;
        col_cands_.clear();
        for (int f = 0; f < kBins; ++f) {
            const size_t idx = static_cast<size_t>(f) * cols + c;
            if (peaks_[idx] != 0) {
                col_cands_.emplace_back(sgram_[idx], f);
            }
        }
        std::sort(col_cands_.begin(), col_cands_.end(), std::greater<>{});
        for (const auto& [v, f] : col_cands_) {
            const size_t idx = static_cast<size_t>(f) * cols + c;
            if (v >= sthresh_[f]) {
                for (int j = 0; j < kBins; ++j) {
                    const double g = v * gaussian_[kBins + j - f];
                    if (g > sthresh_[j]) sthresh_[j] = g;
                }
                if (c + 1 < cols) {
                    peaks_[idx + 1] = 0;
                }
            } else {
                peaks_[idx] = 0;
            }
        }
        for (int f = 0; f < kBins; ++f) {
            sthresh_[f] *= a_dec_;
        }
    }

    // 6. Collect peaks in column order and form landmarks -> 20-bit hashes
    if (peaks_at_col_.size() < cols) peaks_at_col_.resize(cols);
    for (size_t c = 0; c < cols; ++c) {
        peaks_at_col_[c].clear();
        for (int f = 0; f < kBins; ++f) {
            if (peaks_[static_cast<size_t>(f) * cols + c]) {
                peaks_at_col_[c].push_back(f);
            }
        }
    }

    for (size_t c = 0; c < cols; ++c) {
        for (int f1 : peaks_at_col_[c]) {
            int pairs = 0;
            const size_t c_end = std::min(cols, c + static_cast<size_t>(kTargetDt));
            for (size_t c2 = c + kMinDt; c2 < c_end && pairs < kMaxPairsPerPeak; ++c2) {
                for (int f2 : peaks_at_col_[c2]) {
                    if (std::abs(f2 - f1) < kTargetDf) {
                        const uint32_t b1 = static_cast<uint32_t>(f1) & 0xFFu;
                        const uint32_t df = static_cast<uint32_t>(f2 - f1) & 0x3Fu;
                        const uint32_t dt = static_cast<uint32_t>(c2 - c) & 0x3Fu;
                        const uint32_t hash = (b1 << 12) | (df << 6) | dt;
                        out_hashes.push_back({hash, static_cast<int32_t>(c)});
                        if (++pairs >= kMaxPairsPerPeak) break;
                    }
                }
            }
        }
    }
}

} // namespace gamesub
