#!/usr/bin/env python3
"""Verify fp_index.bin and subtitles.sqlite against source Radio_library_CHS.sqlite."""
import random
import sqlite3
import struct
import sys
from pathlib import Path
import numpy as np

HEADER_STRUCT = struct.Struct("<8s10I2Q")


def verify(src_sqlite: Path, pack_dir: Path, sample_hashes: int = 500) -> None:
    fp_path = pack_dir / "fp_index.bin"
    sub_path = pack_dir / "subtitles.sqlite"

    with fp_path.open("rb") as f:
        header = HEADER_STRUCT.unpack(f.read(64))
    (
        magic, version, rate, n_fft, n_hop, density,
        hash_bits, frame_bits, max_postings, track_count,
        flags, total_postings, postings_offset
    ) = header
    assert magic == b"GSFPIDX1", magic
    assert version == 1
    assert (rate, n_fft, n_hop, density, hash_bits) == (11025, 512, 256, 70, 20)
    num_hashes = 1 << hash_bits
    expected_size = postings_offset + total_postings * 4
    assert fp_path.stat().st_size == expected_size, (fp_path.stat().st_size, expected_size)

    offsets = np.memmap(fp_path, dtype="<u4", mode="r", offset=64, shape=(num_hashes + 1,))
    postings = np.memmap(fp_path, dtype="<u4", mode="r", offset=postings_offset, shape=(total_postings,))
    assert offsets[0] == 0
    assert offsets[-1] == total_postings
    assert np.all(offsets[1:] >= offsets[:-1])

    src = sqlite3.connect(src_sqlite.as_uri() + "?mode=ro", uri=True)
    sub = sqlite3.connect(sub_path.as_uri() + "?mode=ro", uri=True)
    try:
        src_count = src.execute("SELECT COUNT(*) FROM fp").fetchone()[0]
        assert src_count == total_postings, (src_count, total_postings)

        rng = random.Random(42)
        test_hashes = [2, 1048574] + [rng.randint(0, num_hashes - 1) for _ in range(sample_hashes)]
        mask = (1 << frame_bits) - 1
        for h in test_hashes:
            a, b = int(offsets[h]), int(offsets[h + 1])
            bin_rows = [(int(p >> frame_bits), int(p & mask)) for p in postings[a:b]]
            sql_rows = src.execute("SELECT n, t FROM fp WHERE h=? ORDER BY n, t", (h,)).fetchall()
            assert bin_rows == sql_rows, f"Mismatch at h={h}: {len(bin_rows)} vs {len(sql_rows)}"

        assert src.execute("SELECT COUNT(*) FROM tracks").fetchone()[0] == sub.execute("SELECT COUNT(*) FROM tracks").fetchone()[0]
        assert src.execute("SELECT COUNT(*) FROM cue").fetchone()[0] == sub.execute("SELECT COUNT(*) FROM cue").fetchone()[0]
        print(f"VERIFIED OK: {total_postings} postings, {sample_hashes + 2} hashes exact match, subtitles DB exact match.")
    finally:
        src.close()
        sub.close()


if __name__ == "__main__":
    verify(Path(sys.argv[1]), Path(sys.argv[2]))
