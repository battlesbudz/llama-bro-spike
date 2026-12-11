# Llama Bro Spike v2 (standalone, not Faraday) — one button

Install, open, tap **Run test**. It downloads everything itself (Qwen3.5-4B brain,
bge-small embedder, public ears), runs the backend/decode/TTFT/tool diagnostics,
asks you to read one sentence aloud, shows the verdict, then **Send result**.
Downloads resume if interrupted. No accounts, no tokens, no settings.

Ears are a stand-in: sherpa-onnx streaming Zipformer English 20M int8 (Apache-2.0,
public). VoxNexus-24M weights are gated on Hugging Face, so VoxNexus itself is
untested by this spike and the verdict says so. Gemma comparison, chat, ambient
always-listening and memory search live under "More options", out of the test path.
No silent backend fallback: diagnostics pin each backend with DevicePolicy.Only
and fail loudly on wrong output.
