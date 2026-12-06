#include "audfprint_extractor.hpp"
#include "fp_index.hpp"
#include "recognition_session.hpp"

#include <cmath>
#include <fstream>
#include <iostream>
#include <vector>

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "Usage: test_engine <extract|match> ...\n";
        return 1;
    }
    std::string mode = argv[1];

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
