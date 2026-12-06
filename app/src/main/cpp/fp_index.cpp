#include "fp_index.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>

#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#else
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace gamesub {

FpIndex::~FpIndex() {
    close();
}

bool FpIndex::open(const std::string& path, std::string& out_error) {
    close();
#ifdef _WIN32
    HANDLE fh = CreateFileA(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (fh == INVALID_HANDLE_VALUE) {
        out_error = "Cannot open fp_index.bin: " + path;
        return false;
    }
    LARGE_INTEGER sz{};
    if (!GetFileSizeEx(fh, &sz) || sz.QuadPart < static_cast<LONGLONG>(sizeof(IndexHeader))) {
        CloseHandle(fh);
        out_error = "fp_index.bin too small";
        return false;
    }
    HANDLE mh = CreateFileMappingA(fh, nullptr, PAGE_READONLY, 0, 0, nullptr);
    if (!mh) {
        CloseHandle(fh);
        out_error = "CreateFileMapping failed";
        return false;
    }
    void* ptr = MapViewOfFile(mh, FILE_MAP_READ, 0, 0, 0);
    if (!ptr) {
        CloseHandle(mh);
        CloseHandle(fh);
        out_error = "MapViewOfFile failed";
        return false;
    }
    file_handle_ = fh;
    map_handle_ = mh;
    mapped_data_ = ptr;
    mapped_size_ = static_cast<size_t>(sz.QuadPart);
#else
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        out_error = "Cannot open fp_index.bin: " + path;
        return false;
    }
    struct stat st{};
    if (::fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(IndexHeader))) {
        ::close(fd);
        out_error = "fp_index.bin too small";
        return false;
    }
    void* ptr = ::mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
    if (ptr == MAP_FAILED) {
        ::close(fd);
        out_error = "mmap failed";
        return false;
    }
    ::madvise(ptr, static_cast<size_t>(st.st_size), MADV_RANDOM);
    fd_ = fd;
    mapped_data_ = ptr;
    mapped_size_ = static_cast<size_t>(st.st_size);
#endif

    std::memcpy(&header_, mapped_data_, sizeof(IndexHeader));
    if (std::memcmp(header_.magic, "GSFPIDX1", 8) != 0 || header_.version != 1) {
        close();
        out_error = "Invalid GSFPIDX1 header";
        return false;
    }
    if (header_.hash_bits == 0 || header_.hash_bits > 24 || header_.frame_bits == 0 || header_.frame_bits >= 32) {
        close();
        out_error = "Invalid hash_bits or frame_bits";
        return false;
    }
    num_hashes_ = 1u << header_.hash_bits;
    const uint64_t expected_size = header_.postings_offset + header_.total_postings * sizeof(uint32_t);
    if (header_.postings_offset < sizeof(IndexHeader) + (num_hashes_ + 1) * sizeof(uint32_t) ||
        expected_size != mapped_size_) {
        close();
        out_error = "Corrupt fp_index.bin size";
        return false;
    }

    const auto* base = static_cast<const uint8_t*>(mapped_data_);
    offsets_ = reinterpret_cast<const uint32_t*>(base + sizeof(IndexHeader));
    postings_ = reinterpret_cast<const uint32_t*>(base + header_.postings_offset);
    return true;
}

void FpIndex::close() {
#ifdef _WIN32
    if (mapped_data_) UnmapViewOfFile(mapped_data_);
    if (map_handle_) CloseHandle(static_cast<HANDLE>(map_handle_));
    if (file_handle_) CloseHandle(static_cast<HANDLE>(file_handle_));
    file_handle_ = nullptr;
    map_handle_ = nullptr;
#else
    if (mapped_data_) ::munmap(mapped_data_, mapped_size_);
    if (fd_ >= 0) ::close(fd_);
    fd_ = -1;
#endif
    mapped_data_ = nullptr;
    mapped_size_ = 0;
    offsets_ = nullptr;
    postings_ = nullptr;
    num_hashes_ = 0;
}

void FpIndex::set_track_durations(std::vector<double> durations) {
    durations_ = std::move(durations);
}

namespace {
constexpr int64_t kOffsetBias = int64_t{1} << 31;

inline uint64_t pack_key(uint32_t track_n, int32_t d) noexcept {
    return (static_cast<uint64_t>(track_n) << 32) | static_cast<uint32_t>(static_cast<int64_t>(d) + kOffsetBias);
}

inline uint32_t key_track(uint64_t k) noexcept {
    return static_cast<uint32_t>(k >> 32);
}

inline int32_t key_offset(uint64_t k) noexcept {
    return static_cast<int32_t>(static_cast<int64_t>(k & 0xFFFFFFFFu) - kOffsetBias);
}
} // namespace

EvidenceResult MatcherWorkspace::match_window(
    const std::vector<std::shared_ptr<FpIndex>>& indices,
    AudfprintExtractor& extractor,
    const float* pcm,
    size_t count,
    double end_time,
    uint32_t expected_lib,
    uint32_t expected_track,
    double expected_pos,
    const MatchConfig& cfg,
    bool use_combined) {

    EvidenceResult best_ev;
    if (indices.empty() || count < 512) return best_ev;

    const double dur = static_cast<double>(count) / static_cast<double>(cfg.rate);
    const double frame_sec = static_cast<double>(cfg.hop) / static_cast<double>(cfg.rate);

    // Dual-phase query: shift = 0 and shift = hop/2 (128) -- extracted ONCE for all libraries!
    q_unique_.clear();
    for (int shift : {0, cfg.hop / 2}) {
        if (count <= static_cast<size_t>(shift) + 512) continue;
        if (use_combined) {
            extractor.extract_combined(pcm + shift, count - static_cast<size_t>(shift), q_hashes_);
        } else {
            extractor.extract(pcm + shift, count - static_cast<size_t>(shift), q_hashes_);
        }
        for (const auto& ht : q_hashes_) {
            q_unique_.push_back(ht);
        }
    }
    if (q_unique_.empty()) return best_ev;

    std::sort(q_unique_.begin(), q_unique_.end(), [](const HashTime& a, const HashTime& b) {
        return a.hash != b.hash ? a.hash < b.hash : a.time < b.time;
    });
    q_unique_.erase(std::unique(q_unique_.begin(), q_unique_.end(), [](const HashTime& a, const HashTime& b) {
        return a.hash == b.hash && a.time == b.time;
    }), q_unique_.end());

    for (uint32_t lib = 0; lib < static_cast<uint32_t>(indices.size()); ++lib) {
        if (!indices[lib] || !indices[lib]->is_open()) continue;
        const bool check_cont = (expected_track > 0 && expected_lib == lib);
        EvidenceResult ev = match_single_index(
            lib, *indices[lib], dur, frame_sec, end_time,
            check_cont, expected_track, expected_pos, cfg);

        if (ev.discovery.valid) {
            if (!best_ev.discovery.valid || ev.discovery.matched_hashes > best_ev.discovery.matched_hashes) {
                best_ev.discovery = ev.discovery;
            }
        }
        if (ev.continuation.valid) {
            best_ev.continuation = ev.continuation;
        }
        if (ev.ambiguous) {
            best_ev.ambiguous = true;
        }
    }
    return best_ev;
}

EvidenceResult MatcherWorkspace::match_single_index(
    uint32_t lib_index,
    const FpIndex& index,
    double dur,
    double frame_sec,
    double end_time,
    bool check_continuation,
    uint32_t expected_track,
    double expected_pos,
    const MatchConfig& cfg) {

    EvidenceResult ev;
    if (!index.is_open() || q_unique_.empty()) return ev;

    // Collect votes from inverted index
    votes_.clear();
    const uint32_t f_bits = index.frame_bits();
    const uint32_t f_mask = (1u << f_bits) - 1u;

    size_t qi = 0;
    while (qi < q_unique_.size()) {
        const uint32_t h = q_unique_[qi].hash;
        size_t qj = qi + 1;
        while (qj < q_unique_.size() && q_unique_[qj].hash == h) ++qj;

        const auto bkt = index.bucket(h);
        if (bkt.count > 0) {
            for (uint32_t pi = 0; pi < bkt.count; ++pi) {
                const uint32_t packed = bkt.ptr[pi];
                const uint32_t n = packed >> f_bits;
                const int32_t rt = static_cast<int32_t>(packed & f_mask);
                for (size_t k = qi; k < qj; ++k) {
                    const int32_t qt = q_unique_[k].time;
                    const int32_t d = rt - qt;
                    votes_.push_back({pack_key(n, d), h, qt});
                }
            }
        }
        qi = qj;
    }
    if (votes_.empty()) return ev;

    // Sort votes by key = (track_n, offset_d)
    std::sort(votes_.begin(), votes_.end(), [](const VoteEntry& a, const VoteEntry& b) {
        return a.key < b.key;
    });

    // Build per-(track, d) runs and combine +-1 frame upper bounds
    struct Run {
        uint64_t key;
        uint32_t begin;
        uint32_t end;
    };
    // We reuse bins_ for (key, upper_score)
    // First compute runs in a small local or static? Let's just scan votes_ directly!
    // Actually, let's build runs in a vector? Let's add runs or compute upper bounds in-place.
    // Since votes_ is sorted by key, we can collect (key, count) in one pass, then combine +-1!
    bins_.clear();
    {
        size_t i = 0;
        while (i < votes_.size()) {
            const uint64_t k = votes_[i].key;
            size_t j = i + 1;
            while (j < votes_.size() && votes_[j].key == k) ++j;
            bins_.emplace_back(k, static_cast<uint32_t>(j - i));
            i = j;
        }
    }

    // Helper to look up votes for exact key via binary search in votes_
    auto collect_pair_hits = [&](uint32_t n, int32_t d, double span_sec, double fresh_frame,
                                 uint32_t min_fresh_ends,
                                 uint32_t& out_distinct, double& out_age, double& out_pos) -> bool {
        const double pos = static_cast<double>(d) * frame_sec + dur;
        const double track_dur = index.track_duration(n);
        if (pos < 0.0 || pos > track_dur + 0.12) return false;

        int32_t min_qt = INT32_MAX;
        int32_t max_qt = INT32_MIN;
        scratch_hashes_.clear();
        scratch_ends_.clear();

        for (int32_t dx = -1; dx <= 1; ++dx) {
            const uint64_t target_k = pack_key(n, d + dx);
            auto it = std::lower_bound(votes_.begin(), votes_.end(), target_k,
                [](const VoteEntry& v, uint64_t key) { return v.key < key; });
            while (it != votes_.end() && it->key == target_k) {
                const int32_t qt = it->qt;
                if (qt < min_qt) min_qt = qt;
                if (qt > max_qt) max_qt = qt;
                const int32_t end_f = qt + static_cast<int32_t>(it->hash & 63u);
                if (static_cast<double>(end_f) >= fresh_frame) {
                    scratch_ends_.push_back(end_f);
                }
                scratch_hashes_.push_back(it->hash);
                ++it;
            }
        }
        if (scratch_hashes_.empty()) return false;
        if (static_cast<double>(max_qt - min_qt) * frame_sec < span_sec) return false;

        std::sort(scratch_ends_.begin(), scratch_ends_.end());
        scratch_ends_.erase(std::unique(scratch_ends_.begin(), scratch_ends_.end()), scratch_ends_.end());
        if (scratch_ends_.size() < min_fresh_ends) return false;

        std::sort(scratch_hashes_.begin(), scratch_hashes_.end());
        scratch_hashes_.erase(std::unique(scratch_hashes_.begin(), scratch_hashes_.end()), scratch_hashes_.end());

        out_distinct = static_cast<uint32_t>(scratch_hashes_.size());
        const int32_t max_end = scratch_ends_.back();
        out_age = std::max(0.0, dur - static_cast<double>(max_end) * frame_sec);
        out_pos = std::min(pos, track_dur);
        return true;
    };

    // Compute combined +-1 score for each center key in bins_
    // Note: bins_ is sorted by key = (track << 32) | (d + bias), so d-1, d, d+1 are adjacent!
    struct CenterUpper {
        uint64_t key;
        uint32_t upper;
    };
    std::vector<CenterUpper> centers;
    centers.reserve(bins_.size());
    for (size_t i = 0; i < bins_.size(); ++i) {
        const uint64_t k = bins_[i].first;
        const uint32_t n = key_track(k);
        const int32_t d = key_offset(k);
        uint32_t sum = bins_[i].second;
        if (i > 0 && key_track(bins_[i - 1].first) == n && key_offset(bins_[i - 1].first) == d - 1) {
            sum += bins_[i - 1].second;
        }
        if (i + 1 < bins_.size() && key_track(bins_[i + 1].first) == n && key_offset(bins_[i + 1].first) == d + 1) {
            sum += bins_[i + 1].second;
        }
        if (sum >= static_cast<uint32_t>(cfg.min_votes / 2)) {
            centers.push_back({k, sum});
        }
    }
    std::sort(centers.begin(), centers.end(), [](const CenterUpper& a, const CenterUpper& b) {
        return a.upper > b.upper;
    });

    const double fresh_frame = (dur - cfg.fresh) / frame_sec;
    ranked_.clear();
    for (const auto& c : centers) {
        if (ranked_.size() >= 2 && c.upper <= ranked_[1].distinct_hashes) break;
        const uint32_t n = key_track(c.key);
        const int32_t d = key_offset(c.key);

        bool near_existing = false;
        for (const auto& r : ranked_) {
            if (r.track_n == n && std::abs(r.offset_d - d) <= 4) {
                near_existing = true;
                break;
            }
        }
        if (near_existing) continue;

        uint32_t distinct = 0;
        double age = 0.0;
        double pos = 0.0;
        if (collect_pair_hits(n, d, 0.22, fresh_frame, 2, distinct, age, pos)) {
            ranked_.push_back({distinct, n, d, age, pos});
            std::sort(ranked_.begin(), ranked_.end(), [](const Candidate& a, const Candidate& b) {
                return a.distinct_hashes > b.distinct_hashes;
            });
        }
    }

    if (!ranked_.empty()) {
        const uint32_t best = ranked_[0].distinct_hashes;
        const uint32_t second = ranked_.size() > 1 ? ranked_[1].distinct_hashes : 0;
        const bool normal_accept = best >= static_cast<uint32_t>(cfg.min_votes) &&
            static_cast<double>(best) >= cfg.margin * static_cast<double>(std::max<uint32_t>(1, second));
        const bool noisy_accept = best >= 7 &&
            static_cast<double>(best) >= 2.0 * static_cast<double>(std::max<uint32_t>(1, second));
        if (normal_accept || noisy_accept) {
            const double conf = std::min(1.0, static_cast<double>(best) / (2.0 * cfg.min_votes)) *
                                (1.0 - static_cast<double>(second) / static_cast<double>(std::max<uint32_t>(1, best)));
            ev.discovery = {true, lib_index, ranked_[0].track_n, ranked_[0].pos, end_time, conf, best, second, ranked_[0].age};
        } else if (ranked_.size() > 1 && second >= static_cast<uint32_t>(cfg.min_votes / 2)) {
            ev.ambiguous = true;
        }
    }

    // Continuation check near expected playhead if locked
    if (check_continuation && expected_track > 0) {
        const int32_t center_d = static_cast<int32_t>(std::llround((expected_pos - dur) / frame_sec));
        const int32_t radius = static_cast<int32_t>(std::floor(cfg.jump / frame_sec));
        const double cont_fresh_frame = (dur - 1.2) / frame_sec;
        uint32_t best_cont_distinct = 0;
        Candidate best_cont{};
        for (const auto& b : bins_) {
            if (key_track(b.first) != expected_track) continue;
            const int32_t d = key_offset(b.first);
            if (std::abs(d - center_d) > radius) continue;
            uint32_t distinct = 0;
            double age = 0.0;
            double pos = 0.0;
            if (collect_pair_hits(expected_track, d, 0.05, cont_fresh_frame, 1, distinct, age, pos)) {
                if (distinct >= static_cast<uint32_t>(cfg.track_votes) && distinct > best_cont_distinct) {
                    best_cont_distinct = distinct;
                    best_cont = {distinct, expected_track, d, age, pos};
                }
            }
        }
        if (best_cont_distinct > 0) {
            const double conf = std::min(1.0, static_cast<double>(best_cont_distinct) / (2.0 * cfg.min_votes));
            ev.continuation = {true, lib_index, best_cont.track_n, best_cont.pos, end_time, conf, best_cont_distinct, 0, best_cont.age};
        }
    }

    return ev;
}

void MatcherWorkspace::nominate_candidates(
    const FpIndex& index,
    AudfprintExtractor& extractor,
    const float* pcm,
    size_t count,
    uint32_t min_votes,
    double fresh_sec,
    size_t max_candidates,
    std::vector<Nomination>& out_candidates) {

    out_candidates.clear();
    if (!index.is_open() || count < 512) return;

    const double rate = static_cast<double>(AudfprintExtractor::kSampleRate);
    const double hop = static_cast<double>(AudfprintExtractor::kHop);
    const double dur = static_cast<double>(count) / rate;
    const double frame_sec = hop / rate;
    const double fresh_frame = (dur - fresh_sec) / frame_sec;

    // Dual-lane (combined + raw) & dual-phase (0, hop/2) for noisy/short police clips
    q_unique_.clear();
    for (int shift : {0, AudfprintExtractor::kHop / 2}) {
        if (count <= static_cast<size_t>(shift) + 512) continue;
        extractor.extract_combined(pcm + shift, count - static_cast<size_t>(shift), q_hashes_);
        for (const auto& ht : q_hashes_) q_unique_.push_back(ht);
        extractor.extract(pcm + shift, count - static_cast<size_t>(shift), q_hashes_);
        for (const auto& ht : q_hashes_) q_unique_.push_back(ht);
    }
    if (q_unique_.empty()) return;

    std::sort(q_unique_.begin(), q_unique_.end(), [](const HashTime& a, const HashTime& b) {
        return a.hash != b.hash ? a.hash < b.hash : a.time < b.time;
    });
    q_unique_.erase(std::unique(q_unique_.begin(), q_unique_.end(), [](const HashTime& a, const HashTime& b) {
        return a.hash == b.hash && a.time == b.time;
    }), q_unique_.end());

    votes_.clear();
    const uint32_t f_bits = index.frame_bits();
    const uint32_t f_mask = (1u << f_bits) - 1u;
    size_t qi = 0;
    while (qi < q_unique_.size()) {
        const uint32_t h = q_unique_[qi].hash;
        size_t qj = qi + 1;
        while (qj < q_unique_.size() && q_unique_[qj].hash == h) ++qj;

        const auto bkt = index.bucket(h);
        if (bkt.count > 0) {
            for (uint32_t pi = 0; pi < bkt.count; ++pi) {
                const uint32_t packed = bkt.ptr[pi];
                const uint32_t n = packed >> f_bits;
                const int32_t rt = static_cast<int32_t>(packed & f_mask);
                for (size_t k = qi; k < qj; ++k) {
                    const int32_t qt = q_unique_[k].time;
                    votes_.push_back({pack_key(n, rt - qt), h, qt});
                }
            }
        }
        qi = qj;
    }
    if (votes_.empty()) return;

    std::sort(votes_.begin(), votes_.end(), [](const VoteEntry& a, const VoteEntry& b) {
        return a.key < b.key;
    });

    bins_.clear();
    {
        size_t i = 0;
        while (i < votes_.size()) {
            const uint64_t k = votes_[i].key;
            size_t j = i + 1;
            while (j < votes_.size() && votes_[j].key == k) ++j;
            bins_.emplace_back(k, static_cast<uint32_t>(j - i));
            i = j;
        }
    }

    struct CenterUpper {
        uint64_t key;
        uint32_t upper;
    };
    std::vector<CenterUpper> centers;
    centers.reserve(bins_.size());
    for (size_t i = 0; i < bins_.size(); ++i) {
        const uint64_t k = bins_[i].first;
        const uint32_t n = key_track(k);
        const int32_t d = key_offset(k);
        uint32_t sum = bins_[i].second;
        if (i > 0 && key_track(bins_[i - 1].first) == n && key_offset(bins_[i - 1].first) == d - 1) {
            sum += bins_[i - 1].second;
        }
        if (i + 1 < bins_.size() && key_track(bins_[i + 1].first) == n && key_offset(bins_[i + 1].first) == d + 1) {
            sum += bins_[i + 1].second;
        }
        if (sum >= min_votes) {
            centers.push_back({k, sum});
        }
    }
    std::sort(centers.begin(), centers.end(), [](const CenterUpper& a, const CenterUpper& b) {
        return a.upper > b.upper;
    });

    const double cap = static_cast<double>(std::max<uint32_t>(1, index.max_postings()));
    const double log1p_cap = std::log1p(cap);

    std::vector<Nomination> ranked;
    const size_t limit = std::min<size_t>(centers.size(), 96);
    for (size_t i = 0; i < limit; ++i) {
        const uint32_t n = key_track(centers[i].key);
        const int32_t d = key_offset(centers[i].key);
        const double pos = static_cast<double>(d) * frame_sec + dur;
        const double track_dur = index.track_duration(n);
        if (pos < 0.0 || pos > track_dur + 0.12) continue;

        scratch_hashes_.clear();
        scratch_ends_.clear();
        for (int32_t dx = -1; dx <= 1; ++dx) {
            const uint64_t target_k = pack_key(n, d + dx);
            auto it = std::lower_bound(votes_.begin(), votes_.end(), target_k,
                [](const VoteEntry& v, uint64_t key) { return v.key < key; });
            while (it != votes_.end() && it->key == target_k) {
                const int32_t end_f = it->qt + static_cast<int32_t>(it->hash & 63u);
                if (static_cast<double>(end_f) >= fresh_frame) {
                    scratch_ends_.push_back(end_f);
                }
                scratch_hashes_.push_back(it->hash);
                ++it;
            }
        }
        if (scratch_ends_.empty()) continue;

        std::sort(scratch_hashes_.begin(), scratch_hashes_.end());
        scratch_hashes_.erase(std::unique(scratch_hashes_.begin(), scratch_hashes_.end()), scratch_hashes_.end());
        const uint32_t distinct = static_cast<uint32_t>(scratch_hashes_.size());
        if (distinct < min_votes) continue;

        double rarity = 0.0;
        for (uint32_t h : scratch_hashes_) {
            const uint32_t cnt = index.bucket(h).count;
            rarity += 1.0 + std::max(0.0, std::log((cap + 1.0) / (1.0 + static_cast<double>(cnt)))) / log1p_cap;
        }
        const int32_t max_end = *std::max_element(scratch_ends_.begin(), scratch_ends_.end());
        const double age = std::max(0.0, dur - static_cast<double>(max_end) * frame_sec);
        const double clamped_pos = std::min(pos, track_dur);

        bool merged = false;
        for (auto& r : ranked) {
            if (r.track_n == n && std::abs(r.pos - clamped_pos) <= 0.24) {
                if (rarity > r.score) {
                    r = {n, distinct, rarity, clamped_pos, age};
                }
                merged = true;
                break;
            }
        }
        if (!merged) {
            ranked.push_back({n, distinct, rarity, clamped_pos, age});
        }
    }

    std::sort(ranked.begin(), ranked.end(), [](const Nomination& a, const Nomination& b) {
        return a.score != b.score ? a.score > b.score : a.count > b.count;
    });
    if (ranked.size() > max_candidates) {
        ranked.resize(max_candidates);
    }
    out_candidates = std::move(ranked);
}

} // namespace gamesub
