#!/usr/bin/env python3
"""Convert a GameSub SQLite library (e.g. Radio_library_CHS.sqlite) into:
1. fp_index.bin: mmap-friendly compact 20-bit audfprint inverted index
2. subtitles.sqlite: lightweight metadata + tracks + cues DB (no fp table)

Binary format GSFPIDX1 (little-endian):
  Header (64 bytes):
    0..8   : magic b"GSFPIDX1"
    8..12  : uint32 version = 1
    12..16 : uint32 sample_rate = 11025
    16..20 : uint32 n_fft = 512
    20..24 : uint32 n_hop = 256
    24..28 : uint32 density = 70
    28..32 : uint32 hash_bits = 20  (buckets = 1 << 20 = 1048576)
    32..36 : uint32 frame_bits (e.g. 19)
    36..40 : uint32 max_postings = 240
    40..44 : uint32 track_count (max track id n)
    44..48 : uint32 flags = 0
    48..56 : uint64 total_postings
    56..64 : uint64 postings_offset
  Body:
    offsets : uint32[(1 << hash_bits) + 1]  (at byte 64)
    postings: uint32[total_postings]        (at postings_offset, 8-byte aligned)
      each posting = (n << frame_bits) | t
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sqlite3
import struct
import time
from pathlib import Path

import numpy as np

MAGIC = b"GSFPIDX1"
VERSION = 1
HASH_BITS = 20
NUM_HASHES = 1 << HASH_BITS
HEADER_STRUCT = struct.Struct("<8s10I2Q")  # 8 + 40 + 16 = 64 bytes


def extract_display_names(title: str, info_json: str | None) -> tuple[str, str, str]:
    """Return (station_zh, station_en, category) from track info JSON."""
    if not info_json:
        return "", "", ""
    try:
        info = json.loads(info_json)
    except Exception:
        return "", "", ""
    if not isinstance(info, dict):
        return "", "", ""

    prog = info.get("official_program_names") or {}
    station_zh = prog.get("zh-Hans") or prog.get("zh-Hant") or ""
    station_en = prog.get("en") or ""

    if not station_en:
        refs = info.get("refs")
        if isinstance(refs, list) and refs and isinstance(refs[0], dict):
            station_en = refs[0].get("station") or refs[0].get("program") or ""

    cats = info.get("categories")
    category = cats[0] if isinstance(cats, list) and cats else ""
    return station_zh, station_en, category


def convert(src_sqlite: Path, out_dir: Path, max_postings: int = 240) -> dict:
    t0 = time.perf_counter()
    src_sqlite = src_sqlite.resolve()
    out_dir = out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    fp_path = out_dir / "fp_index.bin"
    sub_path = out_dir / "subtitles.sqlite"
    manifest_path = out_dir / "manifest.json"

    conn = sqlite3.connect(src_sqlite.as_uri() + "?mode=ro", uri=True)
    try:
        meta = dict(conn.execute("SELECT key, value FROM meta"))
        sig = meta.get("fingerprint")
        if sig != "[1, 11025, 70, 512, 256]":
            raise ValueError(f"Unsupported fingerprint signature: {sig}")

        row_stats = conn.execute(
            "SELECT COUNT(*), MIN(h), MAX(h), MIN(n), MAX(n), MIN(t), MAX(t) FROM fp"
        ).fetchone()
        total_rows, min_h, max_h, min_n, max_n, min_t, max_t = row_stats
        if total_rows == 0:
            raise ValueError("fp table is empty")
        if min_h < 0 or max_h >= NUM_HASHES:
            raise ValueError(f"Hash out of 20-bit range: [{min_h}, {max_h}]")
        if min_n < 0 or min_t < 0:
            raise ValueError(f"Negative track/frame: min_n={min_n}, min_t={min_t}")

        frame_bits = max(1, int(max_t).bit_length())
        track_bits = max(1, int(max_n).bit_length())
        if frame_bits + track_bits > 32:
            raise ValueError(
                f"Cannot pack (n, t) into uint32: track_bits={track_bits}, frame_bits={frame_bits}"
            )

        # Build offsets & packed postings directly from ordered fp scan
        # Note: fp PRIMARY KEY is (h, n, t) WITHOUT ROWID, so scanning fp is already sorted by (h, n, t)!
        offsets = np.zeros(NUM_HASHES + 1, dtype=np.uint32)
        postings_offset = ((64 + offsets.nbytes + 7) // 8) * 8
        assert postings_offset % 8 == 0

        tmp_fp = fp_path.with_suffix(".bin.tmp")
        written = 0
        last_h = -1
        with tmp_fp.open("wb") as f:
            f.write(b"\x00" * postings_offset)
            cur = conn.execute("SELECT h, n, t FROM fp ORDER BY h, n, t")
            while True:
                batch = cur.fetchmany(500_000)
                if not batch:
                    break
                arr = np.asarray(batch, dtype=np.uint32)
                hs = arr[:, 0]
                ns = arr[:, 1]
                ts = arr[:, 2]

                # Update offsets for any hash transitions
                if last_h < 0:
                    first_h = int(hs[0])
                    offsets[: first_h + 1] = 0
                else:
                    if int(hs[0]) != last_h:
                        offsets[last_h + 1 : int(hs[0]) + 1] = written

                diffs = np.flatnonzero(hs[1:] != hs[:-1])
                for idx in diffs:
                    h_prev = int(hs[idx])
                    h_next = int(hs[idx + 1])
                    offsets[h_prev + 1 : h_next + 1] = written + idx + 1

                last_h = int(hs[-1])
                packed = ((ns << frame_bits) | ts).astype("<u4")
                packed.tofile(f)
                written += len(batch)

            offsets[last_h + 1 :] = written
            assert written == total_rows

            header = HEADER_STRUCT.pack(
                MAGIC,
                VERSION,
                11025,
                512,
                256,
                70,
                HASH_BITS,
                frame_bits,
                max_postings,
                int(max_n),
                0,
                int(total_rows),
                int(postings_offset),
            )
            f.seek(0)
            f.write(header)
            offsets.astype("<u4").tofile(f)

        tmp_fp.replace(fp_path)

        # Build lightweight subtitles.sqlite
        tmp_sub = sub_path.with_suffix(".sqlite.tmp")
        if tmp_sub.exists():
            tmp_sub.unlink()
        sub = sqlite3.connect(tmp_sub)
        try:
            sub.executescript(
                """
                PRAGMA journal_mode=OFF;
                PRAGMA synchronous=OFF;
                CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
                CREATE TABLE tracks(
                    n INTEGER PRIMARY KEY,
                    id TEXT UNIQUE,
                    title TEXT,
                    duration REAL,
                    station_zh TEXT,
                    station_en TEXT,
                    category TEXT
                );
                CREATE TABLE cue(
                    n INTEGER,
                    a REAL,
                    b REAL,
                    src TEXT,
                    zh TEXT,
                    speaker TEXT
                );
                CREATE INDEX cue_n_a ON cue(n, a);
                """
            )
            sub.executemany(
                "INSERT INTO meta(key, value) VALUES(?, ?)", list(meta.items())
            )
            track_rows = []
            for n, aid, title, duration, info in conn.execute(
                "SELECT n, id, title, duration, info FROM tracks ORDER BY n"
            ):
                szh, sen, cat = extract_display_names(title, info)
                track_rows.append((n, aid, title, duration, szh, sen, cat))
            sub.executemany(
                "INSERT INTO tracks(n, id, title, duration, station_zh, station_en, category) VALUES(?,?,?,?,?,?,?)",
                track_rows,
            )
            cue_rows = conn.execute(
                "SELECT n, a, b, src, zh, speaker FROM cue ORDER BY n, a"
            ).fetchall()
            sub.executemany(
                "INSERT INTO cue(n, a, b, src, zh, speaker) VALUES(?,?,?,?,?,?)",
                cue_rows,
            )
            sub.commit()
            sub.execute("VACUUM")
        finally:
            sub.close()
        tmp_sub.replace(sub_path)

        counts = offsets[1:] - offsets[:-1]
        hot_count = int(np.count_nonzero(counts > max_postings))
        info = {
            "format": "GSFPIDX1",
            "edition": meta.get("subtitle_edition", ""),
            "tracks": len(track_rows),
            "cues": len(cue_rows),
            "postings": int(total_rows),
            "frame_bits": frame_bits,
            "max_postings": max_postings,
            "hot_hashes": hot_count,
            "fp_index_bytes": fp_path.stat().st_size,
            "subtitles_bytes": sub_path.stat().st_size,
            "elapsed_seconds": round(time.perf_counter() - t0, 2),
        }
        manifest_path.write_text(
            json.dumps(info, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        return info
    finally:
        conn.close()


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("source", type=Path, help="Path to Radio_library_CHS.sqlite")
    ap.add_argument("out_dir", type=Path, help="Output directory for resource pack")
    ap.add_argument("--max-postings", type=int, default=240)
    args = ap.parse_args()
    result = convert(args.source, args.out_dir, args.max_postings)
    print(json.dumps(result, ensure_ascii=False, indent=2))
