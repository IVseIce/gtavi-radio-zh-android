#include "recognition_session.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GameSubNative", __VA_ARGS__)
#else
#define LOGI(...) ((void)0)
#endif

namespace gamesub {

namespace {
struct Biquad {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    double z1 = 0, z2 = 0;

    static Biquad highpass(double sr, double fc, double q = 0.70710678) {
        const double w0 = 2.0 * 3.14159265358979323846 * fc / sr;
        const double cw = std::cos(w0), sw = std::sin(w0);
        const double alpha = sw / (2.0 * q);
        const double a0 = 1.0 + alpha;
        return {
            (1.0 + cw) * 0.5 / a0,
            -(1.0 + cw) / a0,
            (1.0 + cw) * 0.5 / a0,
            (-2.0 * cw) / a0,
            (1.0 - alpha) / a0,
            0.0, 0.0
        };
    }

    static Biquad lowpass(double sr, double fc, double q = 0.70710678) {
        const double w0 = 2.0 * 3.14159265358979323846 * fc / sr;
        const double cw = std::cos(w0), sw = std::sin(w0);
        const double alpha = sw / (2.0 * q);
        const double a0 = 1.0 + alpha;
        return {
            (1.0 - cw) * 0.5 / a0,
            (1.0 - cw) / a0,
            (1.0 - cw) * 0.5 / a0,
            (-2.0 * cw) / a0,
            (1.0 - alpha) / a0,
            0.0, 0.0
        };
    }

    void process(float* buf, size_t n) noexcept {
        for (size_t i = 0; i < n; ++i) {
            const double x = static_cast<double>(buf[i]);
            const double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            buf[i] = static_cast<float>(y);
        }
    }
};

void suppress_impulses(float* buf, size_t n, float thresh_mult, float cap_mult) {
    constexpr size_t kFrame = 256;
    const size_t n_frames = n / kFrame;
    if (n_frames < 8) return;
    std::vector<float> rms_list(n_frames);
    for (size_t fi = 0; fi < n_frames; ++fi) {
        const float* p = &buf[fi * kFrame];
        float ss = 0.0f;
        for (size_t j = 0; j < kFrame; ++j) ss += p[j] * p[j];
        rms_list[fi] = std::sqrt(ss / static_cast<float>(kFrame));
    }
    std::vector<float> sorted_rms = rms_list;
    std::nth_element(sorted_rms.begin(), sorted_rms.begin() + n_frames / 2, sorted_rms.end());
    const float med = sorted_rms[n_frames / 2];
    if (med > 1e-4f) {
        const float thresh = med * thresh_mult;
        const float cap = med * cap_mult;
        for (size_t fi = 0; fi < n_frames; ++fi) {
            if (rms_list[fi] > thresh) {
                const float scale = cap / rms_list[fi];
                float* p = &buf[fi * kFrame];
                for (size_t j = 0; j < kFrame; ++j) p[j] *= scale;
            }
        }
    }
}
} // namespace

RecognitionSession::RecognitionSession(std::vector<std::shared_ptr<FpIndex>> indices, int input_sample_rate)
    : indices_(std::move(indices)),
      ring_(static_cast<size_t>(std::max(16000, input_sample_rate)) * 4), // 4s ring buffer
      resampler_(input_sample_rate),
      extractor_(kWindowSamples + 1024),
      tracker_(tracker_cfg_) {
    pop_buf_.resize(8192);
    resampled_buf_.resize(8192);
    window_buf_.resize(kWindowSamples, 0.0f);
    clean_buf_.resize(kWindowSamples, 0.0f);
}

void RecognitionSession::configure(double silence_db, int min_votes, double margin, double mic_gain) {
    tracker_cfg_.silence_db = silence_db;
    tracker_.set_config(tracker_cfg_);
    match_cfg_.min_votes = std::max(3, min_votes);
    match_cfg_.margin = std::max(1.05, margin);
    mic_gain_.store(std::clamp(mic_gain, 0.1, 10.0), std::memory_order_relaxed);
}

void RecognitionSession::reset() {
    ring_.clear();
    resampler_.reset(resampler_.input_rate());
    tracker_.reset();
    window_len_ = 0;
    step_counter_ = 0;
    std::fill(window_buf_.begin(), window_buf_.end(), 0.0f);
}

bool RecognitionSession::attach_police(
    const std::string& fp_index_path,
    const std::string& pack_dir,
    const std::vector<double>& durations,
    uint32_t police_lib_index,
    std::string& out_error) {
    police_lib_index_ = police_lib_index;
    return police_matcher_.open(fp_index_path, pack_dir, durations, out_error);
}

void RecognitionSession::set_police_enabled(bool enabled) noexcept {
    police_enabled_ = enabled;
}

void RecognitionSession::push_pcm16(const int16_t* samples, size_t count) {
    constexpr size_t kChunk = 1024;
    float tmp[kChunk];
    const float gain = static_cast<float>(mic_gain_.load(std::memory_order_relaxed)) / 32768.0f;
    size_t offset = 0;
    while (offset < count) {
        const size_t n = std::min(kChunk, count - offset);
        for (size_t i = 0; i < n; ++i) {
            tmp[i] = static_cast<float>(samples[offset + i]) * gain;
        }
        ring_.push(tmp, n);
        offset += n;
    }
}

void RecognitionSession::push_float(const float* samples, size_t count) {
    const float gain = static_cast<float>(mic_gain_.load(std::memory_order_relaxed));
    if (std::abs(gain - 1.0f) < 1e-4f) {
        ring_.push(samples, count);
        return;
    }
    constexpr size_t kChunk = 1024;
    float tmp[kChunk];
    size_t offset = 0;
    while (offset < count) {
        const size_t n = std::min(kChunk, count - offset);
        for (size_t i = 0; i < n; ++i) {
            tmp[i] = samples[offset + i] * gain;
        }
        ring_.push(tmp, n);
        offset += n;
    }
}

double RecognitionSession::compute_tail_db() const noexcept {
    if (window_len_ == 0) return -100.0;
    const size_t tail_n = std::min<size_t>(window_len_, static_cast<size_t>(0.35 * kTargetRate));
    const float* tail = &window_buf_[window_len_ - tail_n];
    double sum_sq = 0.0;
    for (size_t i = 0; i < tail_n; ++i) {
        const double s = static_cast<double>(tail[i]);
        sum_sq += s * s;
    }
    const double rms = std::sqrt(sum_sq / static_cast<double>(tail_n));
    return 20.0 * std::log10(std::max(1e-5, rms));
}

StepSnapshot RecognitionSession::step(double now_sec) {
    const auto t_start = std::chrono::steady_clock::now();

    // Drain ring buffer and resample into sliding window
    while (true) {
        const size_t popped = ring_.pop(pop_buf_.data(), pop_buf_.size());
        if (popped == 0) break;
        const size_t out_n = resampler_.process(pop_buf_.data(), popped, resampled_buf_.data(), resampled_buf_.size());
        if (out_n > 0) {
            if (out_n >= kWindowSamples) {
                std::memcpy(window_buf_.data(), &resampled_buf_[out_n - kWindowSamples], kWindowSamples * sizeof(float));
                window_len_ = kWindowSamples;
            } else if (window_len_ + out_n <= kWindowSamples) {
                std::memcpy(&window_buf_[window_len_], resampled_buf_.data(), out_n * sizeof(float));
                window_len_ += out_n;
            } else {
                const size_t shift = (window_len_ + out_n) - kWindowSamples;
                const size_t keep = window_len_ - shift;
                std::memmove(window_buf_.data(), &window_buf_[shift], keep * sizeof(float));
                std::memcpy(&window_buf_[keep], resampled_buf_.data(), out_n * sizeof(float));
                window_len_ = kWindowSamples;
            }
        }
    }

    StepSnapshot snap;
    if (window_len_ < kWarmupSamples) {
        snap.level_db = compute_tail_db();
        snap.state = static_cast<int>(tracker_.current().state);
        return snap;
    }

    const double level_db = compute_tail_db();
    const bool silent = level_db < tracker_cfg_.silence_db;

    uint32_t exp_lib = 0, exp_track = 0;
    double exp_pos = 0.0;
    const bool has_exp = tracker_.has_expected(now_sec, exp_lib, exp_track, exp_pos);

    EvidenceResult ev;
    if (!silent) {
        ++step_counter_;
        if (police_enabled_ && police_matcher_.is_open()) {
            MatchResult pol_res = police_matcher_.match_window(
                matcher_,
                extractor_,
                window_buf_.data(),
                window_len_,
                now_sec,
                police_lib_index_);
            if (pol_res.valid) {
                // Stage-2 WVT1/SPF1 verified -> instant 1-hit lock for short police clips
                pol_res.matched_hashes = std::max<uint32_t>(12u, pol_res.matched_hashes);
                pol_res.runner_up = 0;
                ev.discovery = pol_res;
            }
        }

        const bool run_regular = !ev.discovery.valid && (!police_enabled_ || (step_counter_ % 2 == 0));
        if (run_regular) {
            // Tier 1: Click-suppressed full band (density = 70)
            std::memcpy(clean_buf_.data(), window_buf_.data(), window_len_ * sizeof(float));
            suppress_impulses(clean_buf_.data(), window_len_, 3.5f, 3.0f);

            extractor_.set_density(AudfprintExtractor::kDensity);
            ev = matcher_.match_window(
                indices_,
                extractor_,
                clean_buf_.data(),
                window_len_,
                now_sec,
                exp_lib,
                has_exp ? exp_track : 0u,
                exp_pos,
                match_cfg_);

            // Tier 2: 200 Hz HPF (strips car engine rumble / sub-bass) + tighter impulse clamp + density 120
            if (!ev.discovery.valid && !ev.continuation.valid) {
                std::memcpy(clean_buf_.data(), window_buf_.data(), window_len_ * sizeof(float));
                Biquad::highpass(kTargetRate, 200.0).process(clean_buf_.data(), window_len_);
                suppress_impulses(clean_buf_.data(), window_len_, 2.8f, 2.5f);
                extractor_.set_density(120.0);
                ev = matcher_.match_window(
                    indices_,
                    extractor_,
                    clean_buf_.data(),
                    window_len_,
                    now_sec,
                    exp_lib,
                    has_exp ? exp_track : 0u,
                    exp_pos,
                    match_cfg_);
            }

            // Tier 3: 300-3400 Hz Speech Band-Pass (isolates radio dialogue from engine + tire screech/sirens)
            if (!ev.discovery.valid && !ev.continuation.valid) {
                std::memcpy(clean_buf_.data(), window_buf_.data(), window_len_ * sizeof(float));
                Biquad::highpass(kTargetRate, 300.0).process(clean_buf_.data(), window_len_);
                Biquad::lowpass(kTargetRate, 3400.0).process(clean_buf_.data(), window_len_);
                suppress_impulses(clean_buf_.data(), window_len_, 2.5f, 2.2f);
                extractor_.set_density(140.0);
                ev = matcher_.match_window(
                    indices_,
                    extractor_,
                    clean_buf_.data(),
                    window_len_,
                    now_sec,
                    exp_lib,
                    has_exp ? exp_track : 0u,
                    exp_pos,
                    match_cfg_);
            }

            // Tier 4: Temporal/spectral whitening + 4-band stratified pruning (breaks through heavy engine roar)
            if (!ev.discovery.valid && !ev.continuation.valid) {
                extractor_.set_density(120.0);
                ev = matcher_.match_window(
                    indices_,
                    extractor_,
                    window_buf_.data(),
                    window_len_,
                    now_sec,
                    exp_lib,
                    has_exp ? exp_track : 0u,
                    exp_pos,
                    match_cfg_,
                    true);
            }
            extractor_.set_density(AudfprintExtractor::kDensity);
        }
    }

    uint32_t dur_lib = 0, dur_track = 0;
    if (ev.discovery.valid) { dur_lib = ev.discovery.lib_index; dur_track = ev.discovery.track_n; }
    else if (ev.continuation.valid) { dur_lib = ev.continuation.lib_index; dur_track = ev.continuation.track_n; }
    double track_dur = 0.0;
    if (dur_track > 0) {
        if (police_matcher_.is_open() && dur_lib == police_lib_index_) {
            track_dur = police_matcher_.track_duration(dur_track);
        } else if (dur_lib < indices_.size() && indices_[dur_lib]) {
            track_dur = indices_[dur_lib]->track_duration(dur_track);
        }
    }

    const int old_state = static_cast<int>(tracker_.current().state);
    const Timeline& line = tracker_.update(ev, now_sec, silent, track_dur);

    const auto t_end = std::chrono::steady_clock::now();
    const double elapsed_ms = std::chrono::duration<double, std::milli>(t_end - t_start).count();

    LOGI("step win=%zu db=%.1f silent=%d exp=(%d,l=%u,t=%u,p=%.2f) disc=(%d,l=%u,t=%u,p=%.2f,v=%u/%u) cont=(%d,l=%u,t=%u,p=%.2f,v=%u) st=%d->%d l=%u t=%u p=%.2f ms=%.1f",
         window_len_, level_db, silent ? 1 : 0,
         has_exp ? 1 : 0, exp_lib, exp_track, exp_pos,
         ev.discovery.valid ? 1 : 0, ev.discovery.lib_index, ev.discovery.track_n, ev.discovery.offset_seconds, ev.discovery.matched_hashes, ev.discovery.runner_up,
         ev.continuation.valid ? 1 : 0, ev.continuation.lib_index, ev.continuation.track_n, ev.continuation.offset_seconds, ev.continuation.matched_hashes,
         old_state, static_cast<int>(line.state), line.lib_index, line.track_n, line.pos, elapsed_ms);

    snap.state = static_cast<int>(line.state);
    snap.lib_index = line.lib_index;
    snap.track_n = line.track_n;
    snap.pos_sec = line.pos;
    snap.confidence = line.match.confidence;
    snap.votes = static_cast<int>(line.match.matched_hashes);
    snap.level_db = level_db;
    snap.match_ms = elapsed_ms;
    snap.revision = line.revision;
    return snap;
}

} // namespace gamesub
