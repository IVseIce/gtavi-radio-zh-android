#!/usr/bin/env python3
"""Import GameSub 2.2.x compact libraries (radio, music, npc) from a GameSub distribution
into Android-ready packs:
  packs/<kind>/fp_index.bin      (GSFPIDX1 mmap-friendly binary index)
  packs/<kind>/subtitles.sqlite  (tracks + cue joined by integer n)
  packs/<kind>/manifest.json
"""
from __future__ import annotations

import argparse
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
HEADER_STRUCT = struct.Struct("<8s10I2Q")


def extract_display_names(kind: str, title: str, info_json: str | None) -> tuple[str, str, str]:
    if not info_json:
        return "", "", kind
    try:
        info = json.loads(info_json)
    except Exception:
        return "", "", kind
    if not isinstance(info, dict):
        return "", "", kind

    if kind == "music":
        artist = info.get("artist") or ""
        song = info.get("display_title") or info.get("title") or title
        return f"♪ {song}", artist, "music"

    if kind == "npc":
        ctx = info.get("resource_family") or info.get("context_name") or ""
        return "NPC 对话", ctx, "npc"

    prog = info.get("official_program_names") or {}
    station_zh = prog.get("zh-Hans") or prog.get("zh-Hant") or ""
    station_en = prog.get("en") or ""
    if not station_en:
        refs = info.get("refs")
        if isinstance(refs, list) and refs and isinstance(refs[0], dict):
            station_en = refs[0].get("station") or refs[0].get("program") or ""
    cats = info.get("categories")
    category = cats[0] if isinstance(cats, list) and cats else kind
    return station_zh, station_en, category


def convert_one(gamesub_dir: Path, kind: str, out_dir: Path, lang: str = "zh-Hans") -> dict:
    t0 = time.perf_counter()
    src_dir = gamesub_dir / kind
    out_dir.mkdir(parents=True, exist_ok=True)

    prefix = "npc." if kind == "npc" else ""
    idx_meta = json.loads((src_dir / f"{prefix}postings.index.json").read_text(encoding="utf-8"))
    if idx_meta["signature"] != "[1, 11025, 70, 512, 256]":
        raise ValueError(f"{kind}: unsupported signature {idx_meta['signature']}")
    if idx_meta["storage"] != "packed32":
        raise ValueError(f"{kind}: unsupported storage {idx_meta['storage']}")

    frame_bits = int(idx_meta["frame_bits"])
    max_postings = int(idx_meta["cap"])
    max_track = int(idx_meta["maximum_track"])

    offsets = np.load(src_dir / f"{prefix}postings.offsets.npy", mmap_mode="r", allow_pickle=False)
    packed = np.load(src_dir / f"{prefix}postings.packed.npy", mmap_mode="r", allow_pickle=False)
    assert offsets.shape == (NUM_HASHES + 1,), offsets.shape
    total_postings = len(packed)
    assert int(offsets[-1]) == total_postings

    postings_offset = ((64 + offsets.nbytes + 7) // 8) * 8
    fp_path = out_dir / "fp_index.bin"
    tmp_fp = fp_path.with_suffix(".bin.tmp")
    with tmp_fp.open("wb") as f:
        header = HEADER_STRUCT.pack(
            MAGIC, VERSION, 11025, 512, 256, 70, HASH_BITS,
            frame_bits, max_postings, max_track, 0, total_postings, postings_offset
        )
        f.write(header)
        np.asarray(offsets, dtype="<u4").tofile(f)
        pad = postings_offset - f.tell()
        if pad > 0:
            f.write(b"\x00" * pad)
        # Stream copy packed in chunks
        for start in range(0, total_postings, 2_000_000):
            np.asarray(packed[start : start + 2_000_000], dtype="<u4").tofile(f)
    tmp_fp.replace(fp_path)

    # Build subtitles.sqlite
    tracks_db_path = src_dir / ("fingerprints.sqlite" if kind == "npc" else "tracks.sqlite")
    subs_db_path = src_dir / f"subtitles.{lang}.sqlite"

    tconn = sqlite3.connect(tracks_db_path.as_uri() + "?mode=ro", uri=True)
    sconn = sqlite3.connect(subs_db_path.as_uri() + "?mode=ro", uri=True)

    sub_out = out_dir / "subtitles.sqlite"
    tmp_sub = sub_out.with_suffix(".sqlite.tmp")
    if tmp_sub.exists():
        tmp_sub.unlink()

    out_db = sqlite3.connect(tmp_sub)
    try:
        out_db.executescript(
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
        meta_items = dict(tconn.execute("SELECT key, value FROM meta"))
        meta_items.update(dict(sconn.execute("SELECT key, value FROM meta")))
        out_db.executemany("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)", list(meta_items.items()))

        id_to_n = {}
        track_rows = []
        for n, aid, title, dur, info in tconn.execute("SELECT n, id, title, duration, info FROM tracks ORDER BY n"):
            id_to_n[aid] = n
            szh, sen, cat = extract_display_names(kind, title, info)
            track_rows.append((n, aid, title, dur, szh, sen, cat))
        out_db.executemany(
            "INSERT INTO tracks(n, id, title, duration, station_zh, station_en, category) VALUES(?,?,?,?,?,?,?)",
            track_rows,
        )

        cue_rows = []
        for aid, a, b, src, zh, sp in sconn.execute("SELECT audio_id, a, b, src, zh, speaker FROM subtitle_cue ORDER BY audio_id, a"):
            n = id_to_n.get(aid)
            if n is not None:
                cue_rows.append((n, a, b, src, zh, sp))
        cue_rows.sort(key=lambda r: (r[0], r[1]))
        out_db.executemany("INSERT INTO cue(n, a, b, src, zh, speaker) VALUES(?,?,?,?,?,?)", cue_rows)
        out_db.commit()
        out_db.execute("VACUUM")
    finally:
        out_db.close()
        tconn.close()
        sconn.close()
    tmp_sub.replace(sub_out)

    manifest = {
        "id": kind,
        "format": "GSFPIDX1",
        "edition": meta_items.get("subtitle_edition") or meta_items.get("audio_revision") or "2026-12-06-r2",
        "tracks": len(track_rows),
        "cues": len(cue_rows),
        "postings": total_postings,
        "frame_bits": frame_bits,
        "max_postings": max_postings,
        "fp_index_bytes": fp_path.stat().st_size,
        "subtitles_bytes": sub_out.stat().st_size,
        "elapsed_seconds": round(time.perf_counter() - t0, 2),
    }
    (out_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return manifest


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("gamesub_dir", type=Path)
    ap.add_argument("out_packs_dir", type=Path)
    ap.add_argument("--kinds", nargs="+", default=["radio", "music", "npc"])
    args = ap.parse_args()
    results = {}
    for k in args.kinds:
        results[k] = convert_one(args.gamesub_dir, k, args.out_packs_dir / k)
    print(json.dumps(results, ensure_ascii=False, indent=2))
