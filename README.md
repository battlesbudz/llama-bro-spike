# Llama Bro Spike v4 (standalone, not Faraday) — one button

If an older Llama Bro Spike (v2 or v3) is installed, uninstall it once before installing v4. Old builds used throwaway signing keys. Uninstalling deletes the downloaded models and saved token, so the license/token steps and downloads redo once. After v4, updates install in place and keep everything.

Backend crashes (for example the NPU) are contained in a probe process, recorded in the log and result, and the test continues automatically.

Install, open, and tap **Run test**. The app guides you through the VoxNexus
license once and remembers that step. Tap **Create token**, create a Hugging Face
read token, and tap Copy. On return, the app captures it from the clipboard; if
clipboard capture does not work, paste the `hf_` token in the main gate area and
tap **Save token**. Gate progress survives leaving the app or activity recreation.

The app then downloads what it needs (Qwen3.5-4B brain, bge-small embedder, and
VoxNexus-ASR-en-24M ears), runs backend/decode/TTFT/tool diagnostics, asks you to
read one sentence aloud, shows the verdict, then **Send result**. Downloads
resume if interrupted. Backend crashes are contained in a probe process,
recorded, and the test continues automatically. No settings in the path.

Parakeet check (2026-12-11): no 27 MB equivalent exists. Smallest Parakeet is
110M (~91 MB q4 GGUF / sherpa-onnx int8, offline, not streaming); TDT 0.6B is
~640 MB int8, WER ~6.1–6.9% vs VoxNexus 8.03% offline / 9.00% streaming
(vendor/leaderboard scopes differ), CC-BY-4.0. Better accuracy, 25x the size,
no streaming — a possible second ears arm later, not a VoxNexus replacement.

Gemma comparison, chat, ambient always-listening and memory search live under
"More options", out of the test path. No silent backend fallback: diagnostics
pin each backend with DevicePolicy.Only and fail loudly on wrong output.
