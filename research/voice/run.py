"""Transcribe full.wav with each Gemini speech model, with and without vocabulary.
Usage: run.py <variant>   variants: batch, batch-vocab, tlive, tlive-vocab, live4, live4-vocab
Writes out/<variant>.txt (+ .time with latency info)."""
import asyncio, os, sys, time, wave, json
from google import genai
from google.genai import types

HERE = os.path.dirname(os.path.abspath(__file__))
VOCAB = ["crew", "crewd", "auneme", "dotfiles", "morse", "rencal", "fulldna", "daybook",
         "monorepo", "cosmos-latte", "caldir", "CalDAV", "sox", "install.sh",
         "src/session.cpp", "bin/test", "cleanTitle", "stripStatusGlyphs", "phase",
         "GitHub Actions", "macOS", "TestFlight", "Gemini Transcribe Live 1", "OSC 7501",
         "rebase", "main", "PR", "#FFD60A"]
client = genai.Client(api_key=os.environ["GEMINI_API_KEY"], http_options=types.HttpOptions(api_version="v1beta"))
live_client = genai.Client(api_key=os.environ["GEMINI_API_KEY"], http_options=types.HttpOptions(api_version=os.environ.get("LIVE_API", "v1alpha")))
pcm = open(os.path.join(HERE, "full.wav"), "rb").read()[44:]
wav = open(os.path.join(HERE, "full.wav"), "rb").read()


def tcfg(vocab):
    return types.AudioTranscriptionConfig(custom_vocabulary=VOCAB if vocab else None,
                                          language_codes=["en-GB", "en-US"])


def batch(vocab):
    t = time.time()
    import base64
    tc = {"mode": {"type": "verbatim"}}
    if vocab: tc["custom_vocabulary"] = VOCAB
    r = client.interactions.create(
        model="gemini-transcribe-1",
        input=[{"type": "audio", "data": base64.b64encode(wav).decode(), "mime_type": "audio/wav"}],
        generation_config={"transcription_config": tc})
    text = "".join(c.text for st in r.steps if getattr(st, "content", None) for c in st.content if getattr(c, "text", None))
    return text, {"seconds": round(time.time() - t, 2)}


async def live(model, vocab):
    if model == "gemini-transcribe-live-1":
        cfg = types.LiveConnectConfig(input_audio_transcription=tcfg(vocab))
    else:
        cfg = types.LiveConnectConfig(
            response_modalities=["AUDIO"], input_audio_transcription=tcfg(vocab),
            realtime_input_config=types.RealtimeInputConfig(
                automatic_activity_detection=types.AutomaticActivityDetection(disabled=True)),
            system_instruction="You are a test harness listener. Reply only with 'ok'.")
    parts, lat = [], []
    last_sent = [0.0]
    async with live_client.aio.live.connect(model=model, config=cfg) as s:
        async def send():
            chunk = 3200  # 100 ms of 16 kHz s16
            manual = model != "gemini-transcribe-live-1"
            if manual: await s.send_realtime_input(activity_start=types.ActivityStart())
            for i in range(0, len(pcm), chunk):
                await s.send_realtime_input(audio=types.Blob(data=pcm[i:i+chunk], mime_type="audio/pcm;rate=16000"))
                last_sent[0] = time.time()
                await asyncio.sleep(0.1)  # real time, like a phone would
            await asyncio.sleep(1.0)
            if manual: await s.send_realtime_input(activity_end=types.ActivityEnd())
            else: await s.send_realtime_input(audio_stream_end=True)
        async def recv():
            async for m in s.receive():
                sc = m.server_content
                if sc and sc.input_transcription and sc.input_transcription.text:
                    parts.append(sc.input_transcription.text)
                    lat.append(round(time.time() - last_sent[0], 2))
        st = asyncio.create_task(send())
        rt = asyncio.create_task(recv())
        await st
        try:
            await asyncio.wait_for(asyncio.shield(rt), timeout=8)
        except asyncio.TimeoutError:
            rt.cancel()
    lat.sort()
    return "".join(parts), {"chunks": len(parts),
                            "median_lag_s": lat[len(lat)//2] if lat else None}


v = sys.argv[1]
vocab = v.endswith("-vocab")
base = v.removesuffix("-vocab")
if base == "batch":
    text, info = batch(vocab)
else:
    text, info = asyncio.run(live({"tlive": "gemini-transcribe-live-1", "live4": "gemini-4-live"}[base], vocab))
os.makedirs(os.path.join(HERE, "out"), exist_ok=True)
open(os.path.join(HERE, "out", v + ".txt"), "w").write(text)
open(os.path.join(HERE, "out", v + ".json"), "w").write(json.dumps(info))
print(v, info, len(text), "chars")
