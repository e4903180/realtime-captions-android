"""Assembles the interjection dialogs (see spec.json) from TTS clips.

usage: make_interjections.py <out dir>   (clips are in <out dir>/clips, made by generate.ps1)
Writes <out dir>/wavs/ij_<n>_<gap>.wav and truth/ij_<n>_<gap>.json; interjection segments carry
"kind": "interjection". Every dialog is assembled with all three gaps (pause, short, overlap).
"""
import json
import pathlib
import sys
import wave

import numpy as np

SR = 16000
HERE = pathlib.Path(__file__).resolve().parent


def read_wav(path):
    with wave.open(str(path), "rb") as w:
        data = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16)
    return data.astype(np.float32) / 32768.0


def write_wav(path, x):
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = (np.clip(x, -1.0, 1.0) * 32767.0).astype(np.int16)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(pcm.tobytes())


def trim(x, thresh=0.01, pad=0.03):
    idx = np.flatnonzero(np.abs(x) > thresh)
    if idx.size == 0:
        return x
    p = int(pad * SR)
    return x[max(0, idx[0] - p): min(len(x), idx[-1] + p)]


def norm(x):
    return 0.5 * x / (np.max(np.abs(x)) + 1e-9)


def main():
    out = pathlib.Path(sys.argv[1])
    clips = out / "clips"
    spec = json.loads((HERE / "spec.json").read_text(encoding="utf-8"))
    rng = np.random.default_rng(42)
    n_ij = len(spec["interjections"])
    count = 0
    for i, d in enumerate(spec["dialogs"]):
        a = norm(trim(read_wav(clips / f"d{i:02d}_a.wav")))
        b = norm(trim(read_wav(clips / f"d{i:02d}_b.wav")))
        k = i % n_ij
        ij = norm(trim(read_wav(clips / f"i_{d['other']}_{k:02d}.wav")))
        ij_text = spec["interjections"][k]
        for gap in ("pause", "short", "overlap"):
            lead = int(0.8 * SR)
            if gap == "pause":
                g1, g2 = rng.uniform(0.6, 0.9), rng.uniform(0.6, 0.9)
            elif gap == "short":
                g1, g2 = rng.uniform(0.2, 0.3), rng.uniform(0.2, 0.3)
            else:
                g1, g2 = -0.2, rng.uniform(0.2, 0.3)
            a_start = lead
            a_end = a_start + len(a)
            ij_start = a_end + int(g1 * SR)
            ij_end = ij_start + len(ij)
            b_start = ij_end + int(g2 * SR)
            b_end = b_start + len(b)
            total = b_end + int(1.2 * SR)
            mix = np.zeros(total, np.float32)
            mix[a_start:a_end] += a
            mix[ij_start:ij_end] += ij
            mix[b_start:b_end] += b
            name = f"ij_{i:02d}_{gap}"
            write_wav(out / "wavs" / f"{name}.wav", mix)
            segs = [
                {"start": round(a_start / SR, 3), "end": round(a_end / SR, 3), "speaker": d["main"], "text": d["a"]},
                {"start": round(ij_start / SR, 3), "end": round(ij_end / SR, 3), "speaker": d["other"], "text": ij_text,
                 "kind": "interjection", "gap": gap},
                {"start": round(b_start / SR, 3), "end": round(b_end / SR, 3), "speaker": d["main"], "text": d["b"]},
            ]
            truth = {"id": name, "dialog": "ij", "language": "zh-TW", "noise": "clean", "snr_db": None,
                     "duration": round(total / SR, 3), "segments": segs}
            (out / "truth").mkdir(parents=True, exist_ok=True)
            (out / "truth" / f"{name}.json").write_text(json.dumps(truth, ensure_ascii=False, indent=1), encoding="utf-8")
            count += 1
    print(f"wrote {count} dialogs to {out}")


if __name__ == "__main__":
    main()
