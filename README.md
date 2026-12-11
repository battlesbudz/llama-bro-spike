# Llama Bro Spike v2 (standalone, not Faraday) — one button

Install, open, tap **Run test**. First run only: it walks you through the free
VoxNexus license (tap, accept in browser, tap again to create a token, tap Copy,
come back — the app grabs the token from the clipboard itself, nothing to paste).
Then it downloads everything itself (Qwen3.5-4B brain, bge-small embedder,
VoxNexus-ASR-en-24M ears), runs backend/decode/TTFT/tool diagnostics, asks you
to read one sentence aloud, shows the verdict, then **Send result**.
Downloads resume if interrupted. No settings in the path.

Parakeet check (2026-12-11): no 27 MB equivalent exists. Smallest Parakeet is
110M (~91 MB q4 GGUF / sherpa-onnx int8, offline, not streaming); TDT 0.6B is
~640 MB int8, WER ~6.1–6.9% vs VoxNexus 8.03% offline / 9.00% streaming
(vendor/leaderboard scopes differ), CC-BY-4.0. Better accuracy, 25x the size,
no streaming — a possible second ears arm later, not a VoxNexus replacement.

Gemma comparison, chat, ambient always-listening and memory search live under
"More options", out of the test path. No silent backend fallback: diagnostics
pin each backend with DevicePolicy.Only and fail loudly on wrong output.
