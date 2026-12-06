#!/usr/bin/env python3
"""Build external Android-ready Police Radio pack (police_pack.zip) from a GameSub 2.2.x distribution.

Run with GameSub's bundled Python (which includes zstandard, numpy, numba):
  GameSub/runtime/python.exe tools/build_police_pack.py <GameSub_dir> <out_dir>
"""
from __future__ import annotations

import argparse
import json
import shutil
import sqlite3
import struct
import tempfile
import time
import zipfile
from pathlib import Path

import numpy as np
import zstandard

MAGIC = b"GSFPIDX1"
VERSION = 1
HASH_BITS = 20
NUM_HASHES = 1 << HASH_BITS
HEADER_STRUCT = struct.Struct("<8s10I2Q")
BLOCK_TRACKS = 256
RECORD_STRUCT = struct.Struct("<I")


def decode_track_postings(blob_path: Path, offsets: np.ndarray, total_rows: int) -> np.ndarray:
    """Decode delta.zlib track-postings into flat uint32 array."""
    packed = np.empty(total_rows, dtype="<u4")
    with blob_path.open("rb") as stream:
        for first in range(0, len(offsets) - 1, BLOCK_TRACKS):
            end = min(first + BLOCK_TRACKS, len(offsets) - 1)
            lo = int(offsets[first])
            hi = int(offsets[end])
            expected = 4 * (hi - lo)
            (size,) = RECORD_STRUCT.unpack(stream.read(RECORD_STRUCT.size))
            import zlib
            dec = zlib.decompressobj()
            decoded = dec.decompress(stream.read(size), expected + 1)
            if len(decoded) != expected or not dec.eof:
                raise ValueError(f"Corrupt delta block at track {first}")
            if lo == hi:
                continue
            d = np.frombuffer(decoded, dtype="u1").reshape(4, -1).T.copy().view("<u4").ravel()
            starts = offsets[first:end].astype(np.int64) - lo
            starts = np.unique(starts[starts < len(d)])
            total = np.cumsum(d, dtype="<u4")
            correction = np.r_[np.uint32(0), total[starts[1:] - 1]]
            packed[lo:hi] = total - np.repeat(correction, np.diff(np.r_[starts, len(d)]))
    return packed


def build_inverted_kernels():
    try:
        from numba import njit
    except ImportError:
        return None

    @njit
    def count_hashes(data, counts):
        for v in data:
            counts[v & (NUM_HASHES - 1)] += 1

    @njit
    def invert(data, tracks, hot, positions, result, bits, frame_limit):
        for track in range(len(tracks) - 1):
            for i in range(tracks[track], tracks[track + 1]):
                val = data[i]
                h = val & (NUM_HASHES - 1)
                if not hot[h]:
                    frame = val >> HASH_BITS
                    if frame < frame_limit:
                        result[positions[h]] = (track << bits) | frame
                        positions[h] += 1

    return count_hashes, invert


def build_fp_index(dist_police: Path, out_fp: Path) -> dict:
    t0 = time.perf_counter()
    meta = json.loads((dist_police / "unified.postings.index.json").read_text(encoding="utf-8"))
    if meta["signature"] != "[1, 11025, 70, 512, 256]":
        raise ValueError(f"Unsupported signature: {meta['signature']}")

    frame_bits = int(meta["frame_bits"])
    max_postings = int(meta["cap"])
    max_track = int(meta["maximum_track"])
    source_rows = int(meta["source_rows"])
    stored_rows = int(meta["stored_rows"])

    track_offsets = np.load(dist_police / "unified.track-postings.offsets.npy", allow_pickle=False)
    assert int(track_offsets[-1]) == source_rows

    print("[1/4] Decoding track-postings.delta.zlib ...")
    packed = decode_track_postings(dist_police / "unified.track-postings.delta.zlib", track_offsets, source_rows)

    print("[2/4] Inverting into GSFPIDX1 fp_index.bin ...")
    kernels = build_inverted_kernels()
    counts = np.zeros(NUM_HASHES, dtype="<u4")
    if kernels is not None:
        count_hashes, invert = kernels
        count_hashes(packed, counts)
    else:
        hashes = packed & (NUM_HASHES - 1)
        counts = np.bincount(hashes, minlength=NUM_HASHES).astype("<u4")

    hot = counts > max_postings
    offsets = np.zeros(NUM_HASHES + 1, dtype="<u4")
    np.cumsum(np.where(hot, 0, counts), dtype="<u4", out=offsets[1:])
    assert int(offsets[-1]) == stored_rows, f"{offsets[-1]} != {stored_rows}"

    postings_offset = ((64 + offsets.nbytes + 7) // 8) * 8
    tmp_fp = out_fp.with_suffix(".bin.tmp")
    # Allocate postings array on disk via memmap or RAM (~726 MB)
    result = np.empty(stored_rows, dtype="<u4")
    positions = offsets[:-1].copy().astype(np.uint64)
    if kernels is not None:
        _, invert = kernels
        invert(packed, track_offsets, hot, positions, result, frame_bits, 1 << frame_bits)
    else:
        raise RuntimeError("Numba is required for fast inversion; run with GameSub/runtime/python.exe")

    with tmp_fp.open("wb") as f:
        header = HEADER_STRUCT.pack(
            MAGIC, VERSION, 11025, 512, 256, 70, HASH_BITS,
            frame_bits, max_postings, max_track, 0, stored_rows, postings_offset
        )
        f.write(header)
        offsets.tofile(f)
        pad = postings_offset - f.tell()
        if pad > 0:
            f.write(b"\x00" * pad)
        for start in range(0, stored_rows, 4_000_000):
            result[start : start + 4_000_000].tofile(f)

    tmp_fp.replace(out_fp)
    print(f"      fp_index.bin ready ({out_fp.stat().st_size / 1024 / 1024:.1f} MiB) in {time.perf_counter() - t0:.1f}s")
    return {
        "tracks": max_track,
        "postings": stored_rows,
        "frame_bits": frame_bits,
        "max_postings": max_postings,
        "edition": meta.get("audio_revision", "2026-12-06-r2")[:16],
    }


def decompress_zst(src: Path, dst: Path):
    dctx = zstandard.ZstdDecompressor()
    with src.open("rb") as fi, dst.open("wb") as fo:
        dctx.copy_stream(fi, fo)


def build_subtitles_sqlite(dist_police: Path, out_sub: Path) -> int:
    t0 = time.perf_counter()
    print("[3/4] Building compact police subtitles.sqlite ...")
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        tracks_db = tmp / "tracks.sqlite"
        subs_db = tmp / "subs.sqlite"
        decompress_zst(dist_police / "unified.tracks.sqlite.zst", tracks_db)
        decompress_zst(dist_police / "unified.subtitles.zh-Hans.sqlite.zst", subs_db)

        tconn = sqlite3.connect(tracks_db.as_uri() + "?mode=ro", uri=True)
        sconn = sqlite3.connect(subs_db.as_uri() + "?mode=ro", uri=True)

        tmp_out = out_sub.with_suffix(".sqlite.tmp")
        if tmp_out.exists():
            tmp_out.unlink()
        out_db = sqlite3.connect(tmp_out)
        try:
            out_db.executescript(
                """
                PRAGMA journal_mode=OFF;
                PRAGMA synchronous=OFF;
                PRAGMA temp_store=MEMORY;
                CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
                CREATE TABLE tracks(
                    n INTEGER PRIMARY KEY,
                    duration REAL,
                    canon_id INTEGER
                );
                CREATE TABLE cue(
                    canon_id INTEGER,
                    a REAL,
                    b REAL,
                    src TEXT,
                    zh TEXT,
                    speaker TEXT
                );
                """
            )
            meta_items = dict(tconn.execute("SELECT key, value FROM meta"))
            meta_items.update(dict(sconn.execute("SELECT key, value FROM meta")))
            out_db.executemany("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)", list(meta_items.items()))

            # Map canonical_source_id -> integer canon_id
            canon_map: dict[str, int] = {}
            durations: dict[int, float] = {}
            for n, dur in tconn.execute("SELECT n, duration FROM tracks"):
                durations[n] = dur

            track_rows = []
            for n, canon_str in tconn.execute("SELECT n, canonical_source_id FROM reference_sources ORDER BY n"):
                cid = canon_map.get(canon_str)
                if cid is None:
                    cid = len(canon_map) + 1
                    canon_map[canon_str] = cid
                track_rows.append((n, durations.get(n, 0.0), cid))

            out_db.executemany("INSERT INTO tracks(n, duration, canon_id) VALUES(?,?,?)", track_rows)
            del track_rows, durations

            cue_rows = []
            for aid, a, b, src, zh, sp in sconn.execute("SELECT audio_id, a, b, src, zh, speaker FROM subtitle_cue"):
                cid = canon_map.get(aid)
                if cid is not None:
                    cue_rows.append((cid, a, b, src, zh, sp))
            cue_rows.sort(key=lambda r: (r[0], r[1]))
            out_db.executemany("INSERT INTO cue(canon_id, a, b, src, zh, speaker) VALUES(?,?,?,?,?,?)", cue_rows)
            out_db.execute("CREATE INDEX cue_canon_a ON cue(canon_id, a)")
            out_db.commit()
            cue_count = len(cue_rows)
        finally:
            out_db.close()
            tconn.close()
            sconn.close()

        tmp_out.replace(out_sub)
    print(f"      subtitles.sqlite ready ({out_sub.stat().st_size / 1024 / 1024:.1f} MiB, {cue_count} cues) in {time.perf_counter() - t0:.1f}s")
    return cue_count


def export_templates(police_dir: Path, pack_dir: Path):
    print("[4/4] Exporting WVT1 DCT & SPF1 Spectral templates ...")
    # Strip .npy header for zero-overhead C++ mmap/pread
    dct_entries = np.load(police_dir / "unified.dct.entries.npy", allow_pickle=False)
    dct_entries.tofile(pack_dir / "dct.entries.bin")
    shutil.copyfile(police_dir / "unified.dct.packets.bin", pack_dir / "dct.packets.bin")

    spec_entries = np.load(police_dir / "unified.spectral.entries.npy", allow_pickle=False)
    spec_entries.tofile(pack_dir / "spectral.entries.bin")
    shutil.copyfile(police_dir / "unified.spectral.packets.bin", pack_dir / "spectral.packets.bin")


def build_zip(pack_dir: Path, zip_path: Path):
    print(f"Packaging {zip_path.name} (ZIP_STORED) ...")
    t0 = time.perf_counter()
    tmp_zip = zip_path.with_suffix(".zip.tmp")
    if tmp_zip.exists():
        tmp_zip.unlink()
    files = [
        "manifest.json",
        "fp_index.bin",
        "subtitles.sqlite",
        "dct.entries.bin",
        "dct.packets.bin",
        "spectral.entries.bin",
        "spectral.packets.bin",
    ]
    with zipfile.ZipFile(tmp_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=3) as zf:
        for name in files:
            comp = zipfile.ZIP_STORED if name.endswith(".packets.bin") else zipfile.ZIP_DEFLATED
            zf.write(pack_dir / name, arcname=name, compress_type=comp)
    tmp_zip.replace(zip_path)
    print(f"Done: {zip_path} ({zip_path.stat().st_size / 1024 / 1024:.1f} MiB) in {time.perf_counter() - t0:.1f}s")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("gamesub_dir", type=Path)
    ap.add_argument("out_dir", type=Path)
    ap.add_argument("--no-zip", action="store_true")
    args = ap.parse_args()

    dist_police = args.gamesub_dir / ".distribution" / "police"
    police_dir = args.gamesub_dir / "police"
    pack_dir = args.out_dir / "police_pack"
    pack_dir.mkdir(parents=True, exist_ok=True)

    fp_meta = build_fp_index(dist_police, pack_dir / "fp_index.bin")
    cues = build_subtitles_sqlite(dist_police, pack_dir / "subtitles.sqlite")
    export_templates(police_dir, pack_dir)

    total_bytes = sum((pack_dir / f).stat().st_size for f in [
        "fp_index.bin", "subtitles.sqlite",
        "dct.entries.bin", "dct.packets.bin",
        "spectral.entries.bin", "spectral.packets.bin",
    ])
    manifest = {
        "id": "police",
        "format": "gs-police-pack-v1",
        "edition": fp_meta["edition"],
        "tracks": fp_meta["tracks"],
        "cues": cues,
        "postings": fp_meta["postings"],
        "frame_bits": fp_meta["frame_bits"],
        "max_postings": fp_meta["max_postings"],
        "total_bytes": total_bytes,
    }
    (pack_dir / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

    if not args.no_zip:
        build_zip(pack_dir, args.out_dir / "police_pack.zip")


if __name__ == "__main__":
    main()
