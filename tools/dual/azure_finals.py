"""Records Azure's finished sentences for the 雙軌 benchmark (ADR-048, docs/benchmark-dual.md).

Plays each test file to Azure in real time (100 ms chunks paced by the wall clock, like a live
microphone) with the same settings as the apps in 雙軌 mode (ConversationTranscriber, zh-TW,
profanity off; speaker labels are not used). For every finished sentence it keeps the text, where
it is in the audio (offset/duration) and when it arrived, measured from the first audio sent.
The desktop benchmark then replays these against the offline engine without spending money again.

Same files as tools/whisper-bench/cloud_bench.py (about 32 audio minutes, inside Azure's free
5 hours a month on the F0 tier). Key and region come from datasets/azure.env (git-ignored).

    python tools/dual/azure_finals.py [--only cvtw_] [--out tools/dual/results/azure_finals.json]
"""
import argparse
import json
import pathlib
import threading
import time
import wave

import azure.cognitiveservices.speech as speechsdk

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parent.parent
SR = 16000
CHUNK = SR // 10 * 2


def files():
    """Same list as tools/whisper-bench/cloud_bench.py, so the numbers compare with the engine report."""
    prepared = REPO / "datasets" / "prepared"
    out = [(prepared, f"cvtw_{i:02d}") for i in range(16)]
    out += [(prepared, "yttw_dXpko-DEWlA"), (prepared, "yttw_1dy6ME0FEB4")]
    out += [(REPO / "testdata", n) for n in ("zh_clinic", "zh_family_dinner", "zh_meeting", "zh_codeswitch")]
    out += [(REPO / "datasets" / "noise_bench", f"cvtw_00__{k}_{s}dB") for k in ("babble", "restaurant", "tv") for s in (10, 5, 0)]
    return out


def run_one(key, region, d, name):
    with wave.open(str(d / "wavs" / f"{name}.wav"), "rb") as w:
        pcm = w.readframes(w.getnframes())
    cfg = speechsdk.SpeechConfig(subscription=key, region=region)
    cfg.speech_recognition_language = "zh-TW"
    cfg.set_profanity(speechsdk.ProfanityOption.Raw)
    cfg.set_property(speechsdk.PropertyId.SpeechServiceResponse_DiarizeIntermediateResults, "true")
    stream = speechsdk.audio.PushAudioInputStream(speechsdk.audio.AudioStreamFormat(samples_per_second=SR, bits_per_sample=16, channels=1))
    tr = speechsdk.transcription.ConversationTranscriber(speech_config=cfg, audio_config=speechsdk.audio.AudioConfig(stream=stream))
    finals, done, t0, failure = [], threading.Event(), [0.0], []

    def on_final(e):
        if e.result.text:
            start = e.result.offset / 1e7
            finals.append({"text": e.result.text, "start": start, "end": start + e.result.duration / 1e7,
                           "at": time.perf_counter() - t0[0]})

    def on_canceled(e):
        if e.reason == speechsdk.CancellationReason.Error:
            failure.append(f"{e.error_code} {e.error_details}")
        done.set()

    tr.transcribed.connect(on_final)
    tr.session_stopped.connect(lambda e: done.set())
    tr.canceled.connect(on_canceled)
    tr.start_transcribing_async().get()
    t0[0] = time.perf_counter()
    for i in range(0, len(pcm), CHUNK):
        due = t0[0] + (i + CHUNK) / 2 / SR
        wait = due - time.perf_counter()
        if wait > 0:
            time.sleep(wait)
        stream.write(pcm[i:i + CHUNK])
    stream.close()
    done.wait(timeout=60)
    tr.stop_transcribing_async().get()
    if failure:
        raise RuntimeError(failure[0])
    return {"id": name, "dir": str(d), "dur": len(pcm) / 2 / SR, "finals": finals}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="only file ids starting with this")
    ap.add_argument("--out", default=str(HERE / "results" / "azure_finals.json"))
    args = ap.parse_args()
    env = dict(l.split("=", 1) for l in (REPO / "datasets" / "azure.env").read_text(encoding="utf-8").split() if "=" in l)
    key, region = env["AZURE_SPEECH_KEY"].strip(), env["AZURE_SPEECH_REGION"].strip()
    todo = [(d, n) for d, n in files() if n.startswith(args.only) and (d / "wavs" / f"{n}.wav").is_file()]
    print(f"{len(todo)} files, {sum(wave.open(str(d / 'wavs' / f'{n}.wav')).getnframes() for d, n in todo) / SR / 60:.1f} audio minutes", flush=True)
    results = []
    for d, name in todo:  # the free F0 tier allows one stream at a time
        try:
            r = run_one(key, region, d, name)
            print(name, len(r["finals"]), "sentences", flush=True)
        except Exception as e:
            r = {"id": name, "dir": str(d), "error": str(e)[:300]}
            print(name, "ERROR", r["error"], flush=True)
        results.append(r)
    out = pathlib.Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding="utf-8")
    print("wrote", out, f"{sum(r.get('dur', 0) for r in results) / 60:.1f} audio minutes sent")


if __name__ == "__main__":
    main()
