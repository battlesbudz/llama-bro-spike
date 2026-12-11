
# Llama Bro Spike (standalone, not Faraday)

Architecture C spike from the 2026-12-11 scope: Llama Bro 2.4.0-alpha (llama.cpp GGUF)
+ VoxNexus-ASR-en-24M ears via sherpa-onnx + Silero VAD, typed tools with approval,
transcript memory with embeddings search, always-listening foreground service
(transcript-only, pause/delete/retention), in-app diagnostics with kill-criteria verdict
and JSON export. No silent backend fallback: diagnostics pin each backend with
DevicePolicy.Only and fail loudly on wrong output.

Brains (downloaded in-app, not bundled): Qwen3.5-4B Q4_K_M primary,
Gemma 3n E2B Q4_K_M comparison, bge-small-en-v1.5 embedder.
VoxNexus weights are gated on Hugging Face: accept the license there, then paste a
read token in-app or import the four int8 files.
