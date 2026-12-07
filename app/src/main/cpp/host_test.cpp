#include "audfprint_extractor.hpp"
#include "conversation_engine.hpp"
#include "fp_index.hpp"
#include "mic_array_dsp.hpp"
#include "police_matcher.hpp"
#include "recognition_session.hpp"
#include "spectral_denoiser.hpp"
#include "tracker.hpp"

#include <cassert>
#include <cmath>
#include <cstring>
#include <fstream>
#include <iostream>
#include <random>
#include <string>
#include <vector>

namespace {

constexpr double kPi = 3.14159265358979323846;

bool check(bool cond, const char* msg) {
    if (!cond) {
        std::cerr << "[FAIL] " << msg << "\n";
        return false;
    }
    std::cout << "[PASS] " << msg << "\n";
    return true;
}

bool test_mic_array_mirror_and_gcc() {
    std::mt19937 rng(42);
    std::normal_distribution<float> noise(0.0f, 0.015f);

    // 1. Fake-stereo HAL mirror detection (ch1 = 0.85 * ch0)
    gamesub::MicArrayDsp dsp_mirror(48000, 2);
    std::vector<float> buf(48000 * 2, 0.0f);
    for (int i = 0; i < 48000; ++i) {
        const float t = static_cast<float>(i) / 48000.0f;
        const float s = 0.15f * std::sin(2.0f * static_cast<float>(kPi) * 620.0f * t) +
                        0.10f * std::sin(2.0f * static_cast<float>(kPi) * 1450.0f * t) +
                        noise(rng);
        buf[static_cast<size_t>(i) * 2] = s;
        buf[static_cast<size_t>(i) * 2 + 1] = 0.85f * s;
    }
    dsp_mirror.push_interleaved_float(buf.data(), 48000);
    dsp_mirror.process_pending();
    const auto tel_m = dsp_mirror.telemetry();
    if (!check(tel_m.fake_stereo_detected && tel_m.effective_channels == 1,
               "MicArrayDsp collapses HAL fake-stereo mirror to 1 effective channel")) {
        std::cerr << "  got eff=" << tel_m.effective_channels << " mirror=" << tel_m.mirror_channel_mask << "\n";
        return false;
    }

    // 2. Real stereo array with +11 samples @ 48 kHz delay (~7.8cm spacing) + uncorrelated mic self-noise
    gamesub::MicArrayDsp dsp_real(48000, 2);
    std::vector<float> src(48000 * 2, 0.0f);
    for (int i = 0; i < 48000 * 2; ++i) {
        const double t = static_cast<double>(i) / 48000.0;
        // Speech-like FM modulated harmonic chord
        const double env = 0.5 + 0.5 * std::sin(2.0 * kPi * 3.5 * t);
        src[i] = static_cast<float>(env * (
            0.12 * std::sin(2.0 * kPi * 530.0 * t + 1.5 * std::sin(2.0 * kPi * 4.0 * t)) +
            0.09 * std::sin(2.0 * kPi * 1320.0 * t) +
            0.07 * std::sin(2.0 * kPi * 2410.0 * t)));
    }
    constexpr int kDelay = 11;
    std::vector<float> stereo(48000 * 2 * 2, 0.0f);
    for (int i = 0; i < 48000 * 2; ++i) {
        const float n0 = noise(rng) * 1.6f;
        const float n1 = noise(rng) * 1.6f;
        stereo[static_cast<size_t>(i) * 2] = src[i] + n0;
        const int delayed_idx = std::max(0, i - kDelay);
        stereo[static_cast<size_t>(i) * 2 + 1] = src[delayed_idx] + n1;
    }
    // Feed in 1024-frame blocks as Android capture does
    for (size_t off = 0; off < 48000 * 2; off += 1024) {
        const size_t n = std::min<size_t>(1024, 48000 * 2 - off);
        dsp_real.push_interleaved_float(stereo.data() + off * 2, n);
        dsp_real.process_pending();
    }
    const auto tel_r = dsp_real.telemetry();
    std::vector<gamesub::AudioView> views;
    dsp_real.snapshot_views(25909, views);
    const bool gcc_ok = (!tel_r.fake_stereo_detected) &&
                        (tel_r.effective_channels == 2) &&
                        (std::abs(std::abs(tel_r.estimated_tau_samples) - 11.0) <= 1.5) &&
                        (tel_r.mean_coherence > 0.35) &&
                        (views.size() >= 3);
    if (!check(gcc_ok, "MicArrayDsp 48kHz GCC-PHAT delay alignment (+-1.5 samples of true 11-sample lag)")) {
        std::cerr << "  got eff=" << tel_r.effective_channels
                  << " tau=" << tel_r.estimated_tau_samples
                  << " coh=" << tel_r.mean_coherence
                  << " views=" << views.size() << "\n";
        return false;
    }
    return true;
}

bool test_80hz_hpf_pre_agc_mcra() {
    // Feed 35 Hz massive thump + quiet 900 Hz tone into 48 kHz DSP
    gamesub::MicArrayDsp dsp(48000, 1);
    std::vector<float> buf(48000 * 2);
    for (int i = 0; i < 48000 * 2; ++i) {
        const double t = static_cast<double>(i) / 48000.0;
        const double rumble = 0.60 * std::sin(2.0 * kPi * 35.0 * t); // -4 dBFS rumble
        const double speech = 0.008 * std::sin(2.0 * kPi * 950.0 * t) * (0.5 + 0.5 * std::sin(2.0 * kPi * 4.0 * t));
        buf[i] = static_cast<float>(rumble + speech);
    }
    dsp.push_interleaved_float(buf.data(), buf.size());
    dsp.process_pending();
    std::vector<gamesub::AudioView> views;
    dsp.snapshot_views(22050, views);
    if (views.empty()) return check(false, "HPF produced output view");

    const auto stats = gamesub::SpectralDenoiser::analyze_signal(views[0].pcm_11k.data(), views[0].pcm_11k.size());
    if (!check(stats.raw_tail_db < -35.0 && stats.voice_snr_db >= 2.0,
               "80 Hz HPF stripped 35 Hz table rumble cleanly without swamping voice SNR")) {
        std::cerr << "  raw_db=" << stats.raw_tail_db << " voice_snr=" << stats.voice_snr_db << "\n";
        return false;
    }

    std::vector<float> agc_out(views[0].pcm_11k.size());
    const double gain_db = gamesub::SpectralDenoiser::apply_soft_pre_agc(
        views[0].pcm_11k.data(), agc_out.data(), views[0].pcm_11k.size(), stats.raw_tail_db);
    if (!check(gain_db > 10.0, "Soft Pre-AGC boosted quiet UNPROCESSED capture cleanly")) {
        std::cerr << "  gain_db=" << gain_db << "\n";
        return false;
    }

    // MCRA Wiener: stationary noise bin should attenuate, speech bin stay strong
    constexpr size_t cols = 48;
    std::vector<double> mag(gamesub::SpectralDenoiser::kFftBins * cols, 0.01);
    for (size_t c = 0; c < cols; ++c) {
        mag[static_cast<size_t>(25) * cols + c] = 5.0; // steady stationary fan tone @ bin 25
        const double burst = (c >= 18 && c <= 26) ? 8.0 : 0.05;
        mag[static_cast<size_t>(45) * cols + c] = burst; // transient speech peak @ bin 45
    }
    gamesub::SpectralDenoiser::suppress_window_noise(mag.data(), cols);
    const double fan_after = mag[static_cast<size_t>(25) * cols + 22];
    const double speech_after = mag[static_cast<size_t>(45) * cols + 22];
    return check(fan_after < 1.2 && speech_after > 6.0,
                 "MCRA Wiener suppressed steady fan bin while preserving speech burst bin");
}

bool test_band_envelope_ncc() {
    constexpr int rate = 11025;
    constexpr int len = rate * 3;
    std::vector<float> ref(len, 0.0f);
    std::vector<float> qry(len, 0.0f);
    std::vector<float> decoy_sig(len, 0.0f);

    std::mt19937 rng(7);
    std::normal_distribution<float> nrm(0.0f, 0.02f);

    for (int i = 0; i < len; ++i) {
        const double t = static_cast<double>(i) / rate;
        // Multi-syllable amplitude envelope
        const double syll = std::max(0.0, std::sin(2.0 * kPi * 1.4 * t) * std::cos(2.0 * kPi * 0.55 * t));
        const double s_ref = syll * (0.4 * std::sin(2.0 * kPi * 520.0 * t) +
                                     0.3 * std::sin(2.0 * kPi * 1350.0 * t) +
                                     0.25 * std::sin(2.0 * kPi * 2450.0 * t));
        // Query suffers +90 deg / inverted carrier phase shift + 45ms acoustic propagation + room noise!
        const int sh_i = std::max(0, i - 220); // 20ms lag
        const double t2 = static_cast<double>(sh_i) / rate;
        const double syll2 = std::max(0.0, std::sin(2.0 * kPi * 1.4 * t2) * std::cos(2.0 * kPi * 0.55 * t2));
        const double s_qry = syll2 * (-0.4 * std::cos(2.0 * kPi * 520.0 * t2) +
                                      0.3 * std::sin(2.0 * kPi * 1350.0 * t2 + 1.9) -
                                      0.25 * std::sin(2.0 * kPi * 2450.0 * t2 + 1.1));
        ref[i] = static_cast<float>(s_ref);
        qry[i] = static_cast<float>(s_qry) + nrm(rng);

        // Unrelated speech cadence
        const double syll_d = std::max(0.0, std::sin(2.0 * kPi * 3.1 * t + 0.8));
        decoy_sig[i] = static_cast<float>(syll_d * std::sin(2.0 * kPi * 1200.0 * t));
    }

    const auto ok_res = gamesub::PoliceMatcher::verify_band_envelope_ncc(qry, ref, 3.0, true);
    const auto bad_res = gamesub::PoliceMatcher::verify_band_envelope_ncc(decoy_sig, ref, 3.0, true);
    const bool pass = ok_res.ok && !bad_res.ok && ok_res.correlation >= 0.65;
    if (!check(pass, "PoliceMatcher BandEnvelopeNCC passes phase-scrambled speaker signal & rejects decoy")) {
        std::cerr << "  ok=" << ok_res.ok << " corr=" << ok_res.correlation
                  << " decoy_ok=" << bad_res.ok << " bad_corr=" << bad_res.correlation << "\n";
        return false;
    }
    return true;
}

bool test_tracker_relocation_bugfix() {
    gamesub::TrackerConfig cfg;
    cfg.confirm = 2;
    cfg.interval = 0.5;
    gamesub::BroadcastTracker trk(cfg);

    gamesub::EvidenceResult ev0;
    ev0.discovery = {true, 0, 10, 5.0, 10.0, 0.9, 14, 2, 0.05};
    const auto& l0 = trk.update(ev0, 10.0, false, 60.0);
    if (!check(l0.state == gamesub::TrackerState::LOCKED && l0.track_n == 10, "Tracker initial lock on track 10")) {
        return false;
    }

    // Step 1: track 20 appears weakly (6 hashes < instant 11), while track 10 still has continuation
    gamesub::EvidenceResult ev1;
    ev1.discovery = {true, 0, 20, 2.0, 10.5, 0.5, 6, 1, 0.05};
    ev1.continuation = {true, 0, 10, 5.5, 10.5, 0.6, 5, 0, 0.1};
    const auto& l1 = trk.update(ev1, 10.5, false, 60.0);
    if (!check(l1.state == gamesub::TrackerState::LOCKED && l1.track_n == 10,
               "Step 1 during switch maintains track 10 display cleanly")) {
        return false;
    }

    // Step 2: track 20 appears consistently (6 hashes again) -> MUST switch now (bug used to clear candidate_!)
    gamesub::EvidenceResult ev2;
    ev2.discovery = {true, 0, 20, 2.5, 11.0, 0.55, 6, 1, 0.05};
    ev2.continuation = {true, 0, 10, 6.0, 11.0, 0.6, 5, 0, 0.1};
    const auto& l2 = trk.update(ev2, 11.0, false, 60.0);
    return check(l2.state == gamesub::TrackerState::LOCKED && l2.track_n == 20,
                 "Step 2 completes 2-hit track switch without continuation wiping candidate_");
}

bool test_real_npc_index_and_gscnv1(const std::string& npc_fp_path, const std::string& npc_conv_path) {
    gamesub::FpIndex idx;
    std::string err;
    if (!idx.open(npc_fp_path, err)) {
        return check(false, ("Open npc fp_index failed: " + err).c_str());
    }

    // 1. Verify O(log K) hot-bucket lookup matches linear scan on hot buckets > 240
    int verified_hot = 0;
    std::vector<int32_t> bin_res, lin_res;
    for (uint32_t h = 0; h < (1u << 20) && verified_hot < 25; ++h) {
        const auto raw = idx.raw_bucket(h);
        if (raw.count > idx.max_postings() && raw.count > 0) {
            const uint32_t sample_track = raw.ptr[raw.count / 2] >> idx.frame_bits();
            idx.lookup_track_in_bucket(h, sample_track, bin_res);
            lin_res.clear();
            const uint32_t fmask = (1u << idx.frame_bits()) - 1u;
            for (uint32_t i = 0; i < raw.count; ++i) {
                if ((raw.ptr[i] >> idx.frame_bits()) == sample_track) {
                    lin_res.push_back(static_cast<int32_t>(raw.ptr[i] & fmask));
                }
            }
            if (bin_res != lin_res || bin_res.empty()) {
                return check(false, "Hot-bucket O(log K) binary lookup mismatch");
            }
            ++verified_hot;
        }
    }
    if (!check(verified_hot == 25, "Hot-bucket O(log K) lookup exact on 25 >240 buckets in NPC FpIndex")) {
        return false;
    }

    // 2. Verify GSCNV1 conversations.bin mmap & scene narrowing
    gamesub::ConversationEngine cnv;
    if (!cnv.open(npc_conv_path, err)) {
        return check(false, ("Open conversations.bin failed: " + err).c_str());
    }
    // Find first track that places into a topic
    uint32_t anchor_t = 0;
    for (uint32_t t = 1; t <= idx.track_count() && anchor_t == 0; ++t) {
        gamesub::MatchResult m{true, 2, t, 0.5, 10.0, 0.9, 12, 0, 0.05, 12.0, false, 0};
        cnv.observe_match(m, 0.65, nullptr);
        if (cnv.has_live_scene(10.5)) {
            anchor_t = t;
            break;
        }
    }
    std::vector<uint32_t> narrowed;
    cnv.gather_candidates(10.5, narrowed);
    const auto ctel = cnv.telemetry(10.5);
    const bool cnv_ok = (anchor_t > 0) && ctel.active && !narrowed.empty() &&
                        (narrowed.size() <= gamesub::ConversationEngine::kMaxCandidates);
    if (!check(cnv_ok, "GSCNV1 narrows 35,485 NPC tracks down to bounded active dialogue candidates")) {
        std::cerr << "  anchor=" << anchor_t << " active=" << ctel.active
                  << " topic=" << ctel.active_topic << " narrowed=" << narrowed.size() << "\n";
        return false;
    }
    std::cout << "  -> Sample Topic=" << ctel.active_topic
              << " Slot=" << ctel.active_slot << "/" << ctel.active_total_slots
              << " Narrowed=" << narrowed.size() << " / 35485\n";
    return true;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "Usage: test_engine <extract|index|bench_suite> ...\n";
        return 1;
    }
    std::string mode = argv[1];

    if (mode == "bench_suite") {
        bool ok = true;
        ok &= test_mic_array_mirror_and_gcc();
        ok &= test_80hz_hpf_pre_agc_mcra();
        ok &= test_band_envelope_ncc();
        ok &= test_tracker_relocation_bugfix();
        if (argc >= 4) {
            ok &= test_real_npc_index_and_gscnv1(argv[2], argv[3]);
        }
        std::cout << (ok ? "\nALL BENCH SUITE TESTS PASSED\n" : "\nSOME TESTS FAILED\n");
        return ok ? 0 : 3;
    }

    if (mode == "extract" && argc >= 3) {
        std::ifstream f(argv[2], std::ios::binary);
        if (!f) { std::cerr << "Cannot open PCM\n"; return 2; }
        f.seekg(0, std::ios::end);
        size_t bytes = static_cast<size_t>(f.tellg());
        f.seekg(0, std::ios::beg);
        std::vector<float> pcm(bytes / sizeof(float));
        f.read(reinterpret_cast<char*>(pcm.data()), bytes);

        gamesub::AudfprintExtractor ext(pcm.size() + 1024);
        std::vector<gamesub::HashTime> out;
        ext.extract(pcm.data(), pcm.size(), out);
        for (const auto& ht : out) {
            std::cout << ht.time << " " << ht.hash << "\n";
        }
        return 0;
    }

    if (mode == "index" && argc >= 3) {
        gamesub::FpIndex idx;
        std::string err;
        if (!idx.open(argv[2], err)) {
            std::cerr << "Open failed: " << err << "\n";
            return 2;
        }
        std::cout << "Opened index: tracks=" << idx.track_count()
                  << " frame_bits=" << idx.frame_bits()
                  << " max_postings=" << idx.max_postings() << "\n";
        auto b = idx.bucket(2);
        std::cout << "Bucket(2) count=" << b.count << "\n";
        return 0;
    }

    return 1;
}
