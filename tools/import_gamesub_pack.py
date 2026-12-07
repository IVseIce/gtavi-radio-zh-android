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
import unicodedata
from collections import defaultdict
from pathlib import Path
import numpy as np

MAGIC = b"GSFPIDX1"
CONV_MAGIC = b"GSCNV1\x00\x00"
CONV_HEADER_STRUCT = struct.Struct("<8s30I")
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


def _text_key(text: str) -> str:
    return "".join(ch for ch in unicodedata.normalize("NFKC", text).casefold() if ch.isalnum())


def build_conversations_bin(
    conv_json_path: Path,
    out_path: Path,
    meta_items: dict[str, str],
    id_to_n: dict[str, int],
    n_to_dur: dict[int, float],
    cues_by_n: dict[int, list[tuple[str, str]]],
) -> dict[str, int]:
    """Compile upstream conversations.json into mmap-friendly GSCNV1 binary."""
    doc = json.loads(conv_json_path.read_text(encoding="utf-8"))
    if doc.get("version") != 1:
        raise ValueError("Unsupported conversations.json version")
    for key in ("resource_id", "audio_revision"):
        if not meta_items.get(key) or doc.get(key) != meta_items.get(key):
            raise ValueError(f"conversations.json {key} differs from audio resource")

    clips_doc: dict[str, dict] = doc["clips"]
    max_track_n = max(id_to_n.values()) if id_to_n else 0
    if set(clips_doc.keys()) != set(id_to_n.keys()):
        raise ValueError("Conversation audio IDs differ from tracks table")

    role_to_id: dict[str, int] = {}
    voice_to_id: dict[str, int] = {}
    ctx_to_id: dict[str, int] = {}
    ctx_clips: dict[int, list[int]] = defaultdict(list)

    for aid, clip in clips_doc.items():
        if clip["acoustic_id"] not in id_to_n:
            raise ValueError(f"Unknown acoustic_id {clip['acoustic_id']}")
        cid = ctx_to_id.setdefault(clip["context"], len(ctx_to_id))
        voice_to_id.setdefault(clip["voice"], len(voice_to_id))
        ctx_clips[cid].append(id_to_n[aid])

    for t in doc["topics"]:
        for slot in t["slots"]:
            role_to_id.setdefault(slot["role"], len(role_to_id))
            for ch in slot["contexts"]:
                ctx_to_id.setdefault(ch, len(ctx_to_id))

    # Build consensus equivalence classes (0 = missing/invalid cue text)
    consensus_map: dict[tuple[str, str], int] = {}
    clip_consensus = [0] * (max_track_n + 1)
    for aid, n in id_to_n.items():
        cs = cues_by_n.get(n)
        if not cs or any((not src.strip()) or (not zh.strip()) for src, zh in cs):
            clip_consensus[n] = 0
            continue
        k = (
            _text_key(" ".join(src for src, _ in cs)),
            _text_key(" ".join(zh for _, zh in cs)),
        )
        if not k[0] or not k[1]:
            clip_consensus[n] = 0
            continue
        clip_consensus[n] = consensus_map.setdefault(k, len(consensus_map) + 1)

    # Flatten topics, slots, slot_contexts, and clip placements
    string_buf = bytearray()
    topic_records: list[tuple[int, int, int]] = []
    slot_records: list[tuple[int, int, int]] = []
    slot_ctx_ids: list[int] = []
    clip_placements: dict[int, list[tuple[int, int, int, int]]] = defaultdict(list)
    ac_groups: dict[int, list[int]] = defaultdict(list)

    for aid, clip in clips_doc.items():
        n = id_to_n[aid]
        ac_n = id_to_n[clip["acoustic_id"]]
        ac_groups[ac_n].append(n)

    for tidx, topic in enumerate(doc["topics"]):
        slots = topic["slots"]
        if [s["number"] for s in slots] != list(range(1, len(slots) + 1)):
            raise ValueError(f"Non-consecutive slots in topic {topic['id']}")
        name_off = len(string_buf)
        string_buf.extend(topic["id"].encode("utf-8"))
        string_buf.append(0)
        slot_begin = len(slot_records)
        for sidx, slot in enumerate(slots):
            role_id = role_to_id[slot["role"]]
            s_ctx_begin = len(slot_ctx_ids)
            s_ctxs = [ctx_to_id[ch] for ch in slot["contexts"]]
            slot_ctx_ids.extend(s_ctxs)
            slot_records.append((s_ctx_begin, len(s_ctxs), role_id))
            for cid in s_ctxs:
                for n in ctx_clips.get(cid, ()):
                    clip_placements[n].append((tidx, sidx, role_id, 0))
        topic_records.append((slot_begin, len(slots), name_off))

    n_to_voice = [0xFFFF] * (max_track_n + 1)
    n_to_ctx = [0xFFFF] * (max_track_n + 1)
    n_to_ac = [0] * (max_track_n + 1)
    for aid, clip in clips_doc.items():
        n = id_to_n[aid]
        n_to_voice[n] = voice_to_id[clip["voice"]]
        n_to_ctx[n] = ctx_to_id[clip["context"]]
        n_to_ac[n] = id_to_n[clip["acoustic_id"]]

    # Flatten context -> clips
    num_contexts = len(ctx_to_id)
    ctx_spans: list[tuple[int, int]] = []
    flat_ctx_clips: list[int] = []
    for cid in range(num_contexts):
        cbegin = len(flat_ctx_clips)
        clist = sorted(ctx_clips.get(cid, ()))
        flat_ctx_clips.extend(clist)
        ctx_spans.append((cbegin, len(clist)))

    # Flatten acoustic groups & placements per track_n
    flat_ac_groups: list[int] = []
    ac_span_by_ac_n: dict[int, tuple[int, int]] = {}
    for ac_n in sorted(ac_groups.keys()):
        gbegin = len(flat_ac_groups)
        glist = sorted(ac_groups[ac_n])
        flat_ac_groups.extend(glist)
        ac_span_by_ac_n[ac_n] = (gbegin, len(glist))

    flat_placements: list[tuple[int, int, int, int]] = []
    clip_records: list[tuple[int, int, float, int, int, int, int, int, int]] = []
    for n in range(max_track_n + 1):
        ac_n = n_to_ac[n]
        if ac_n == 0:
            clip_records.append((0, 0, 0.0, 0, 0, 0xFFFF, 0xFFFF, 0, 0))
            continue
        pbegin = len(flat_placements)
        pls = clip_placements.get(n, ())
        vid = n_to_voice[n]
        for tidx, sidx, role_id, _ in pls:
            flat_placements.append((tidx, vid, sidx, role_id))
        ag_begin, ag_count = ac_span_by_ac_n.get(ac_n, (0, 0))
        clip_records.append((
            ac_n,
            clip_consensus[n],
            float(n_to_dur.get(n, 0.0)),
            pbegin,
            ag_begin,
            n_to_ctx[n],
            vid,
            len(pls),
            ag_count,
        ))

    def _align8(x: int) -> int:
        return (x + 7) & ~7

    off_topics = 128
    off_slots = _align8(off_topics + len(topic_records) * 8)
    off_slot_ctxs = _align8(off_slots + len(slot_records) * 8)
    off_contexts = _align8(off_slot_ctxs + len(slot_ctx_ids) * 4)
    off_ctx_clips = _align8(off_contexts + len(ctx_spans) * 8)
    off_clips = _align8(off_ctx_clips + len(flat_ctx_clips) * 4)
    off_ac_group_clips = _align8(off_clips + len(clip_records) * 28)
    off_placements = _align8(off_ac_group_clips + len(flat_ac_groups) * 4)
    off_strings = _align8(off_placements + len(flat_placements) * 8)
    total_bytes = _align8(off_strings + len(string_buf))

    tmp_path = out_path.with_suffix(".bin.tmp")
    buf = bytearray(total_bytes)
    header = CONV_HEADER_STRUCT.pack(
        CONV_MAGIC,
        1,
        len(topic_records),
        len(slot_records),
        len(slot_ctx_ids),
        num_contexts,
        len(flat_ctx_clips),
        max_track_n,
        len(flat_ac_groups),
        len(flat_placements),
        len(role_to_id),
        len(voice_to_id),
        len(string_buf),
        off_topics,
        off_slots,
        off_slot_ctxs,
        off_contexts,
        off_ctx_clips,
        off_clips,
        off_ac_group_clips,
        off_placements,
        off_strings,
        total_bytes,
        0, 0, 0, 0, 0, 0, 0, 0,
    )
    buf[0:128] = header

    t_struct = struct.Struct("<IHH")
    for i, rec in enumerate(topic_records):
        t_struct.pack_into(buf, off_topics + i * 8, *rec)
    s_struct = struct.Struct("<IHH")
    for i, rec in enumerate(slot_records):
        s_struct.pack_into(buf, off_slots + i * 8, *rec)
    struct.pack_into(f"<{len(slot_ctx_ids)}I", buf, off_slot_ctxs, *slot_ctx_ids)
    c_struct = struct.Struct("<II")
    for i, rec in enumerate(ctx_spans):
        c_struct.pack_into(buf, off_contexts + i * 8, *rec)
    struct.pack_into(f"<{len(flat_ctx_clips)}I", buf, off_ctx_clips, *flat_ctx_clips)
    cl_struct = struct.Struct("<IIfIIHHHH")
    for i, rec in enumerate(clip_records):
        cl_struct.pack_into(buf, off_clips + i * 28, *rec)
    struct.pack_into(f"<{len(flat_ac_groups)}I", buf, off_ac_group_clips, *flat_ac_groups)
    p_struct = struct.Struct("<HHBBH")
    for i, (tidx, vid, sidx, role_id) in enumerate(flat_placements):
        p_struct.pack_into(buf, off_placements + i * 8, tidx, vid, sidx, role_id, 0)
    buf[off_strings : off_strings + len(string_buf)] = string_buf

    tmp_path.write_bytes(buf)
    tmp_path.replace(out_path)
    return {
        "topics": len(topic_records),
        "clips": len(clips_doc),
        "placements": len(flat_placements),
        "consensus_classes": len(consensus_map),
        "bytes": total_bytes,
    }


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
        n_to_dur = {}
        track_rows = []
        for n, aid, title, dur, info in tconn.execute("SELECT n, id, title, duration, info FROM tracks ORDER BY n"):
            id_to_n[aid] = n
            n_to_dur[n] = float(dur)
            szh, sen, cat = extract_display_names(kind, title, info)
            track_rows.append((n, aid, title, dur, szh, sen, cat))
        out_db.executemany(
            "INSERT INTO tracks(n, id, title, duration, station_zh, station_en, category) VALUES(?,?,?,?,?,?,?)",
            track_rows,
        )

        cue_rows = []
        cues_by_n: dict[int, list[tuple[str, str]]] = defaultdict(list)
        for aid, a, b, src, zh, sp in sconn.execute("SELECT audio_id, a, b, src, zh, speaker FROM subtitle_cue ORDER BY audio_id, a"):
            n = id_to_n.get(aid)
            if n is not None:
                cue_rows.append((n, a, b, src, zh, sp))
                cues_by_n[n].append((src or "", zh or ""))
        cue_rows.sort(key=lambda r: (r[0], r[1]))
        out_db.executemany("INSERT INTO cue(n, a, b, src, zh, speaker) VALUES(?,?,?,?,?,?)", cue_rows)
        out_db.commit()
        out_db.execute("VACUUM")
    finally:
        out_db.close()
        tconn.close()
        sconn.close()
    tmp_sub.replace(sub_out)

    conv_stats = None
    conv_out = out_dir / "conversations.bin"
    conv_json = src_dir / "conversations.json"
    if kind == "npc" and conv_json.exists():
        conv_stats = build_conversations_bin(conv_json, conv_out, meta_items, id_to_n, n_to_dur, cues_by_n)
    elif conv_out.exists():
        conv_out.unlink()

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
        "conversations_bytes": conv_out.stat().st_size if conv_stats else 0,
        "elapsed_seconds": round(time.perf_counter() - t0, 2),
    }
    if conv_stats:
        manifest["conversations"] = conv_stats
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
