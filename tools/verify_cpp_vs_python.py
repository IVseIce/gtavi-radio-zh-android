#!/usr/bin/env python3
"""Verify C++ AudfprintExtractor matches Python landmark.py on synthetic & multi-tone audio,
and test FpIndex + RecognitionSession on fp_index.bin."""
import subprocess
import sys
from pathlib import Path
import numpy as np

REF_PY = Path(
    r"C:\Users\cuicuiV5\.gemini\antigravity\brain\96a63607-7165-4745-ad53-2d4e26b97f26\scratch\refs\Veyra-LocalizationPlus\scripts\gamesub\python"
)
sys.path.insert(0, str(REF_PY))
from gamesub.vendor.landmark import Analyzer, landmarks2hashes


def main():
    exe = Path(sys.argv[1])
    fp_index = Path(sys.argv[2])
    pcm_path = exe.parent / "test_signal.f32"

    # Generate 2.35s rich multi-tone + chirp + noise test signal at 11025 Hz
    rng = np.random.default_rng(1234)
    sr = 11025
    t = np.arange(int(2.35 * sr), dtype=np.float32) / sr
    y = (
        0.35 * np.sin(2 * np.pi * (440 + 180 * t) * t)
        + 0.25 * np.sin(2 * np.pi * (1200 - 300 * t) * t)
        + 0.20 * np.sin(2 * np.pi * 2350 * t) * (np.sin(2 * np.pi * 3.5 * t) > 0)
        + 0.05 * rng.standard_normal(len(t)).astype(np.float32)
    ).astype(np.float32)
    y.tofile(pcm_path)

    # Python reference
    an = Analyzer(70.0)
    an.target_sr = sr
    py_pks = an.find_peaks(y, sr)
    py_lms = an.peaks2landmarks(py_pks)
    py_hashes = [(int(col), int(h)) for col, h in landmarks2hashes(py_lms)]

    # C++ engine
    proc = subprocess.run([str(exe), "extract", str(pcm_path)], capture_output=True, text=True, check=True)
    cpp_hashes = []
    for line in proc.stdout.strip().splitlines():
        c, h = line.split()
        cpp_hashes.append((int(c), int(h)))

    py_set = set(py_hashes)
    cpp_set = set(cpp_hashes)
    overlap = len(py_set & cpp_set)
    print(f"Python hashes: {len(py_hashes)}, C++ hashes: {len(cpp_hashes)}, Exact overlap: {overlap}")
    assert len(py_hashes) > 50, "Too few hashes generated"
    assert py_hashes == cpp_hashes, (
        f"Mismatch! Only in Py: {len(py_set - cpp_set)}, Only in C++: {len(cpp_set - py_set)}"
    )
    print("EXACT 100% MATCH between C++ AudfprintExtractor and Python landmark.py!")

    # Also test index opening
    proc2 = subprocess.run([str(exe), "index", str(fp_index)], capture_output=True, text=True, check=True)
    print(proc2.stdout.strip())


if __name__ == "__main__":
    main()
