# Voice: choosing the speech technology (2026-12-12)

One outdoor recording on AirPods (iPhone, sent via WhatsApp), the 30 phrases
from the roadmap, run through each Gemini speech model with and without a
custom vocabulary. Score: project names and technical terms recognised, out of 32
(plain commands like "approve it" were right everywhere).

| Model | No vocabulary | With vocabulary |
|---|---|---|
| gemini-4-live | 15 | 30 |
| gemini-transcribe-live-1 | 16 | 26 |
| gemini-transcribe-1 (batch) | 19 | 25 |

Decision: design A, one gemini-4-live session as the supervisor, with a
vocabulary built from agent, folder and computer names. See
`share/voice/SPEC.md`.

- `run.py`: the transcription harness (needs `GEMINI_API_KEY`).
- `transcripts/`, `scores.json`: results.
- `raw.py`: checks the supervisor's setup, an announcement and a confirmed
  answer against the live model over a raw socket.
- `wire.txt`: a captured exchange, audio elided.

Caveats: one take, one speaker, recompressed by WhatsApp; the vocabulary
was the script's own names.
