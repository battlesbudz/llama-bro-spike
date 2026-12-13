# Llama Bro Spike v10 (standalone, not Faraday) — one button

v10 updates v9 in place with the pinned spike signing key. The existing model
files and Hugging Face token stay in app storage. Install, open, and tap
**Run test**. The app guides you through the VoxNexus license once, captures a
copied Hugging Face read token (or accepts a pasted `hf_` token), downloads
what it needs, runs the brain/backend diagnostics, asks you to read one sentence,
then shows **Send result**.

**You can leave the app during the test.** The whole run (downloads + brain
matrix) lives in a foreground service with a wake lock; the ongoing
notification shows the live stage and download %. Returning to the app shows
live progress or the result. When the brain part finishes, a notification
asks you to come back and read one sentence for the ears check. Downloads
resume from partial files if the process is killed. **Stop test** (in the app
or the notification) halts the run and keeps partial results and partial
downloads. The v9 matrix is unchanged: Qwen2.5-3B control first, then
Qwen3.5-4B, plain llama.cpp config (threads 6, batch 512, KV F16).

Brain downloads are checked against their exact expected byte count and SHA-256
before use. Interrupted downloads resume through `.part` files; a file that
fails verification is deleted and downloaded once more. Status refreshes use a
verified size/hash/mtime cache and do not rehash multi-gigabyte files.

The SAME Qwen3.5-4B Q4_K_M is retried first, now with the probe running as a
foreground service (top-app priority) and largeHeap; only if 4B still cannot
load/pass does the run download Qwen3.5-2B Q4_K_M (about 1.28 GB) as fallback
and test it identically, both results in one JSON. Each backend remains
explicitly pinned with `DevicePolicy.Only` and runs in a throwaway probe
process. ActivityManager MemoryInfo and memoryClass are captured in results. v6 records pre-load model integrity, `/proc/meminfo`
MemAvailable, and SDK fit estimates; it starts at `UpTo(4096)` and retries a
load failure once at 2048. Loads use zero RAM cache and slot checkpoints,
Q4_0 KV cache, 128 MiB memory reserve, `Warn` memory checks, batch/micro-batch
256, one slot, and save SDK Info logs to app storage. Results include the last
native log lines even when a probe dies.
Backend order is CPU, GPU, then NPU for diagnosis; the chosen passing backend
still follows NPU, GPU, CPU preference. If a verified Gemma model is already
installed, it is tested as a comparison; v6 does not download Gemma in the
one-button run.

The kill criteria and ears flow remain unchanged apart from the phase-0 wording
(4B-class phase-0 wording restored). Backend crashes are contained
and reported; a crash result describes the observed model/backend/device and
does not declare GGUF dead. The v4 signing key is retained so updates install
in place and keep downloaded files and token.

Parakeet check (2026-12-11): no 27 MB equivalent exists. Smallest Parakeet is
110M (~91 MB q4 GGUF / sherpa-onnx int8, offline, not streaming); TDT 0.6B is
~640 MB int8, WER ~6.1–6.9% vs VoxNexus 8.03% offline / 9.00% streaming
(vendor/leaderboard scopes differ), CC-BY-4.0. Better accuracy, 25x the size,
no streaming — a possible second ears arm later, not a VoxNexus replacement.

Gemma comparison, chat, ambient always-listening and memory search live under
"More options", out of the test path. No silent backend fallback: diagnostics
pin each backend with DevicePolicy.Only and fail loudly on wrong output.

See [docs/ANALYSIS.md](docs/ANALYSIS.md) for the v5 device evidence and the v6
memory sizing rationale, model choices, and quality caveat.
