import asyncio, json, os, re, base64
import websockets
spec=open(os.path.expanduser("~/Work/crew/share/voice/SPEC.md")).read()
decls=json.loads(re.search(r"Declarations, given.*?```json\n(.*?)```", spec, re.S).group(1))
prompt=open(os.path.expanduser("~/Work/crew/share/voice/prompt.md")).read()
roster="Agents right now: crew (Claude Code, ~/Work/crew, on omarchy): working; auneme (Codex, ~/Work/auneme, on omarchy): needs you: \"Allow Bash(rm -rf build)?\""
URL="wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
async def main():
  async with websockets.connect(URL, additional_headers={"x-goog-api-key": os.environ["GEMINI_API_KEY"]}, max_size=None) as ws:
    await ws.send(json.dumps({"setup":{"model":"models/gemini-4-live",
      "generationConfig":{"responseModalities":["AUDIO"],"speechConfig":{"voiceConfig":{"prebuiltVoiceConfig":{"voiceName":"Puck"}}}},
      "systemInstruction":{"parts":[{"text":prompt+"\n\n"+roster}]},
      "tools":[{"functionDeclarations":decls}],
      "inputAudioTranscription":{"customVocabulary":["crew","auneme"]},"outputAudioTranscription":{},
      "sessionResumption":{},"contextWindowCompression":{"slidingWindow":{}}}}))
    print("setup ->", (await ws.recv())[:80])
    await ws.send(json.dumps({"clientContent":{"turns":[{"role":"user","parts":[{"text":"[crew] auneme needs you: Allow Bash(rm -rf build)?"}]}],"turnComplete":True}}))
    said=""; calls=[]; audio=0; turns=0
    async def step(stop_after_turns):
      nonlocal said, audio, turns
      while turns<stop_after_turns:
        m=json.loads(await asyncio.wait_for(ws.recv(), 20))
        sc=m.get("serverContent",{})
        if "outputTranscription" in sc: said+=sc["outputTranscription"].get("text","")
        for p in sc.get("modelTurn",{}).get("parts",[]):
          if "inlineData" in p: audio+=len(base64.b64decode(p["inlineData"]["data"]))
        if "toolCall" in m:
          for fc in m["toolCall"]["functionCalls"]:
            calls.append((fc["name"],fc.get("args")))
            resp={"needs_confirmation":True,"readback":"auneme wants to run rm -rf build"} if fc["name"]=="answer" and not fc.get("args",{}).get("confirmed") else {"ok":True}
            await ws.send(json.dumps({"toolResponse":{"functionResponses":[{"id":fc["id"],"name":fc["name"],"response":resp,"scheduling":"WHEN_IDLE"}]}}))
        if sc.get("turnComplete"): turns+=1
    await step(1); print("announce said:", said.strip(), "| audio s:", round(audio/48000,1), "| calls:", calls); said=""
    await ws.send(json.dumps({"realtimeInput":{"text":"Yes, approve it."}}))
    try: await step(3)
    except asyncio.TimeoutError: pass
    print("after yes said:", said.strip(), "| calls:", calls)
asyncio.run(main())
