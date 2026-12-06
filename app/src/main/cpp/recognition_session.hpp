#pragma once

#include "audfprint_extractor.hpp"
#include "fp_index.hpp"
#include "police_matcher.hpp"
#include "resampler.hpp"
#include "ring_buffer.hpp"
#include "tracker.hpp"

#include <atomic>
#include <chrono>
#include <memory>
#include <vector>

namespace gamesub {

struct StepSnapshot {
    int state = 0;          // TrackerState: 0=SEARCHING, 1=SWITCHING, 2=LOCKED, 3=LOST
    uint32_t lib_index = 0; // 0-based index into indices_
    uint32_t track_n = 0;   // 1-based track ID, 0 if none
    double pos_sec = 0.0;   // current position in track (seconds)
    double confidence = 0.0;
    int votes = 0;
    double level_db = -100.0;
    double match_ms = 0.0;
    int revision = 0;
};

/**
 * Coordinates audio ingestion (via lock-free SPSC ring buffer),
 * streaming resampling to 11025 Hz, 2.35s sliding window maintenance,
 * fingerprint matching, and BroadcastTracker state machine.
 */
class RecognitionSession {
public:
    static constexpr int kTargetRate = 11025;
    static constexpr double kWindowSec = 2.35;
    static constexpr double kWarmupSec = 1.5;
    static constexpr size_t kWindowSamples = 25909; // round(2.35 * 11025)
    static constexpr size_t kWarmupSamples = 16538; // round(1.5 * 11025)

    RecognitionSession(std::vector<std::shared_ptr<FpIndex>> indices, int input_sample_rate);

    void configure(double silence_db, int min_votes, double margin, double mic_gain);
    void reset();
    bool attach_police(
        const std::string& fp_index_path,
        const std::string& pack_dir,
        const std::vector<double>& durations,
        uint32_t police_lib_index,
        std::string& out_error);
    void set_police_enabled(bool enabled) noexcept;

    /** Called from audio capture thread (real-time safe, lock-free). */
    void push_pcm16(const int16_t* samples, size_t count);
    void push_float(const float* samples, size_t count);

    /** Called periodically (every ~500ms) from recognition worker thread. */
    StepSnapshot step(double now_sec);

private:
    MatchConfig match_cfg_{};
    TrackerConfig tracker_cfg_{};
    std::vector<std::shared_ptr<FpIndex>> indices_;
    SpscRingBuffer ring_;
    StreamingResampler resampler_;
    AudfprintExtractor extractor_;
    MatcherWorkspace matcher_;
    BroadcastTracker tracker_;
    PoliceMatcher police_matcher_;
    uint32_t police_lib_index_ = 0;
    bool police_enabled_ = false;
    uint64_t step_counter_ = 0;

    std::atomic<double> mic_gain_{1.0};

    // Pre-allocated buffers for recognition thread
    std::vector<float> pop_buf_;
    std::vector<float> resampled_buf_;
    std::vector<float> window_buf_;
    std::vector<float> clean_buf_;
    size_t window_len_ = 0;

    double compute_tail_db() const noexcept;
};

} // namespace gamesub
