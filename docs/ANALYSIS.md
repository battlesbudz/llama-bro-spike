# Spike v3 gate failure analysis

## Field failure

On Fold 6, returning from the Hugging Face browser did not advance the VoxNexus
gate or capture the copied token. Run test could appear to do nothing, and the
Qwen, Gemma, embedder, and ears remained uninstalled.

## Root causes and fixes

1. **Gate state was only in activity memory.** Process death or recreation lost
   `awaitingToken` and `gateStep`. The v3 gate stores `gateStarted`, `gateStep`,
   `awaitingToken`, and `licenseAccepted` in the `spike` SharedPreferences file.
   Gate transitions use `commit()` before opening a browser or changing steps;
   the token remains in the existing `hfToken` preference. Startup restores the
   right gate step and tells the user where they left off.
2. **Showing the gate reset progress.** `showGate()` set the step back to the
   license page on every attempt. The replacement renderer only displays the
   persisted state; Run test advances to a missing prerequisite without
   resetting an accepted license.
3. **License acceptance was not saved.** Returning from a launched license page
   or pressing **I accepted the license** now records `licenseAccepted=true`
   and moves to token creation. It is retained after a 401/403 refusal.
4. **Clipboard reads could happen before focus.** The activity checks on resume,
   on window focus, and again 600 ms after focus. A missing clipboard token gets
   visible status and log feedback. Clipboard reads only happen while the gate
   is active at the token step.
5. **Token validation failed silently.** The shared pure-JVM parser trims
   whitespace and quotes, extracts an `hf_` token from surrounding text, accepts
   alphanumeric, underscore, and hyphen characters, and displays a reason when
   no sufficiently long `hf_` token is present. Tokens are never written to the
   log.
6. **Paste fallback was hidden in More options.** The main gate now includes a
   paste field and **Save token** button, which use the same parser and capture
   path as clipboard detection.
7. **Run test and gate transitions gave no feedback.** Missing prerequisites,
   repeated taps during a running test, browser launches, license advancement,
   token capture, and token refusal now update the status and/or log. Gate UI
   scrolls into view when required.
8. **An unchanged saved token returned silently.** A valid token is now accepted
   even if it matches the saved token; it resumes the test rather than returning
   without feedback.

## State persistence

`GateState` is restored from the `spike` SharedPreferences keys on activity
creation. State transitions synchronously commit the started flag, accepted
license flag, step, and awaiting-token flag. The browser-launch marker is
committed before launching the license page so a return can advance the gate
after activity recreation. Token capture commits `hfToken` and the completed
gate state before starting the test. A 401/403 clears only `hfToken`, preserves
license acceptance, and returns the user to token creation with a license
re-open button.


# Spike v4 NPU crash containment

## Symptom and diagnosis

On Fold 6, v3 completed license/token setup and installed Qwen, Embedder, and
Ears. The test reached 65%, printed `== Backend Npu (pinned, no fallback) ==`,
and force-closed before any sanity line. Reopening and running again died at
the same stage.

The death occurs inside the first `Engine.loadBrain(ctx, QWEN, DeviceKind.Npu)`
call, using `DevicePolicy.Only(Npu)`, context size 8192, and the Qwen3.5-4B
Q4_K_M GGUF on Fold 6 / Snapdragon 8 Gen 3. The likely cause is a native
Hexagon/HTP delegate crash while loading this quantization or architecture
path, or a delegate bug. `catch(Exception)` cannot catch a native crash. This
is not proven to be our configuration, so the model, context size, and backend
pinning remain unchanged to keep the measurement honest.

## Containment and reporting

Each NPU, GPU, CPU, and chosen-backend deep-check arm now runs in its own
throwaway `:probe` process. The main process detects binder death, records the
backend and last breadcrumb stage as a crash, then continues to the next
backend. Probe results and log lines use files in app storage; per-arm
watchdogs stop stuck probes, and each probe kills itself after its arm to free
native memory. There is no silent fallback.

Breadcrumbs are fsynced before test stages, backend arms, and deep sub-stages.
If the app is reopened after a run dies, the status and log show the last
recorded stage, and the breadcrumb tail plus last-crash record are included in
Send result JSON. A contained backend crash is stated plainly in the log,
result JSON, and verdict. The test continues through GPU, CPU, ears, and Send
result when an earlier backend crashes.

Battles installed v3 after uninstalling its predecessor. The v4 pinned signing
key still requires one uninstall from v3; installs after that update in place.


# Spike v4 install-over failure

## Symptom and root cause

On Fold 6, v3 would not install over v2. The signing certificate changed between
builds: v2 had SHA-256 `22b15eba79e9c8e2932ba094575b28a2eaf889c3ec69fbaa1c4cc02fdf0b88bf`,
while v3 had `10c2f9cc38e6150433bc5ac8c00639b0fac0a2ef114db2425f8b8855c136eada`.
The v2 certificate's notBefore time was 2026-12-11 18:50:19 GMT and the v3
certificate's was 2026-12-12 23:49:47 GMT, matching each CI build time and proving
a fresh debug key was generated for each run.
`app/build.gradle.kts` had no `signingConfigs`, and the empty debug build type
let Android Gradle Plugin use its default debug key. CI runs `assembleDebug` on
a fresh `ubuntu-latest` runner each time, so each run generated a new
`~/.android/debug.keystore` and certificate. The versionCode was not the cause:
v2 was 2, v3 was 3, and v4 is 4.

The v2 private key existed only on its ephemeral runner and is unrecoverable,
so one uninstall of v2 is unavoidable before installing v4.

## Fix and signing identity

The spike now commits `app/spike-debug.p12`, a PKCS12 keystore with alias
`androiddebugkey` and the standard debug passwords (`android`). It is assigned
to both debug and release build types. Its certificate SHA-256 fingerprint is
`2E:5A:A3:24:D1:AB:F0:1D:4E:1B:C5:DF:23:31:76:2E:F9:08:3D:70:59:61:EA:33:CD:2E:A0:3A:59:61:39:DC`.

This key is spike-only. The repository is public, so anyone can sign as this
spike. Never reuse it for Faraday or any production app; this package ID is
spike-only. All future builds must keep using this keystore, or install-over
updates will break again.


# Spike v5: verified model and memory-aware crash diagnosis

## v4 evidence

Battles ran v4 twice on a Fold 6 (SM-F956U, Snapdragon 8 Gen 3, Android 17).
The NPU, GPU, and CPU arms all died while loading the same Qwen3.5-4B
Q4_K_M GGUF (2,740,937,888 bytes, `qwen35` architecture); the process
containment worked and WER was 0. CPU failing too means this evidence does not
isolate a backend defect. The published GGUF header was independently checked:
426 tensors, 32 blocks, no MTP/nextn, and internally exact.

## Hypotheses v5 distinguishes

1. v4 never checked byte count or SHA-256. A truncated or resume-spliced GGUF
   could be repeatedly handed to every backend and retained as installed.
2. v4 forced `ContextSize.Fixed(8192)`, bypassing llamabro's memory fit logic.
   On a 12 GB Fold 6, native allocation pressure or LMK termination can look
   like the same binder death as a backend crash. Upstream measurements on a
   16 GB OnePlus found an exact model/context load dropped MemAvailable by about
   3.4–3.8 GB; the SDK's default 1,024 MiB RAM cache and eight roughly 50 MiB
   slot checkpoints were omitted from that projection.
3. All backends failing leaves model/file or shared engine failure plausible;
   without a small CPU embedder control, v4 could not distinguish it from a
   Qwen-specific path.

## v5 changes

- Qwen, Gemma, and embedder now have pinned exact sizes and SHA-256 digests.
  Downloads validate expected bytes before finalizing; install checks stream a
  SHA-256, evict bad existing files and `.part` files, retry once, and fail with
  expected and actual values. A size/hash/mtime preference cache keeps normal
  status refreshes from hashing multi-gigabyte models.
- Brain loads use `ContextSize.UpTo(8192)`, `ramCacheMib = 0`,
  `checkpointsPerSlot = 0`, and `KvCacheType.Q8_0`. Backend selection remains
  pinned with `DevicePolicy.Only`; speculative decoding remains off.
- Llamabro Info logs are timestamped into a capped app-private file. Every
  probe result, including binder-death entries read by the main process, gets
  the last 120 native log lines.
- Before each backend load, diagnostics record model bytes and verified-cache
  status, MemAvailable, and the SDK `estimateFit` result or its error. Load
  reports include context size/reason and memory warning when available.
- The ladder runs CPU, GPU, NPU to establish a CPU control first. Among passing
  devices, chosen-backend preference remains NPU, GPU, CPU. A CPU embedder load
  is recorded before the brain ladder. If all Qwen arms crash, verdict wording
  reports the verified file and memory evidence and does not declare GGUF dead.
  An already-installed verified Gemma gets the same backend ladder; otherwise
  the comparison is explicitly skipped without downloading its 3 GB model.

## What the v5 result can establish

If the file verifies and CPU loads, the model bytes and shared engine path work
for this device; differences on GPU/NPU then narrow the failure to those pinned
backend paths. If CPU/GPU/NPU all crash with the verified file, recorded
MemAvailable, fit estimate, context decision, and native tail provide evidence
to separate memory pressure from a shared parser/runtime failure. If the
embedder CPU control also crashes, the result points toward an engine or file
system level failure rather than Qwen architecture alone. The measurements
still describe this phone, these exact model files, and this SDK build; they do
not establish GGUF as a format-wide failure.

# Spike v6: make the brain fit the 12 GB Fold 6

## v5 device evidence (2026-12-12)

Qwen3.5-4B Q4_K_M file verified good (exact size + SHA-256 match), embedder
CPU control PASS, ears WER 0.167. All brain probes died at load. estimateFit
fits=false on every backend: bytesAtMinimum 3.92 GB (CPU) / 3.98 GB (GPU) /
4.17 GB (NPU) against memoryBudgetBytes 1.50 / 2.38 / 2.31 GB, with
MemAvailable 2.73 / 3.96 / 4.08 GB. Conclusion: memory, not corruption or
architecture.

## Budget formula (SDK bytecode, llamabro 2.4.0-alpha)

budgetMib = max(1, (available - lowMemThreshold - sideFileBytes)/MiB
- ramCacheMib - memoryReserveMib). ModelConfig defaults: ramCacheMib 1024,
memoryReserveMib 512, checkpointsPerSlot 8, batch/microBatch 512,
kvCacheType F16, memoryCheck Warn. v5 zeroed ram cache and checkpoints but
never lowered memoryReserveMib, so 512 MiB was deducted from every budget.
There is no mmap field in ModelConfig; mmap cannot be toggled through this
SDK. memoryCheck Warn (default) lets an over-budget load proceed with a
warning; Refuse would block it. v6 keeps Warn explicitly — honest, not a
guard bypass by lying about memory.

## Options considered (exact HF file sizes)

- Qwen3.5-4B Q3_K_M: 2,293,388,448 B file; estimated minimum still ~3.4 GB,
  above every v5 budget. Rejected.
- Qwen3.5-4B UD-Q2_K_XL: 1,940,825,248 B; fits closer but 2-bit-class quality
  risk on tool selection. Held as fallback.
- Gemma 3n E2B Q4_K_M: 3,026,881,888 B file — larger than the 4B Q4_K_M.
  Comparison arm only, if already installed.
- Qwen3.5-2B Q4_K_M: 1,280,835,840 B, SHA-256
  aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223.
  Chosen as primary. Quality is not assumed: the same sanity, decode, TTFT,
  and tool mini-eval kill criteria measure it; a tool-accuracy fail is a
  measured result.

## v6 changes

- Primary brain Qwen3.5-2B Q4_K_M fallback (see correction below);
  4B spec retained as secondary arm, installed file/cache preserved.
- Memory config on every brain load and fit/budget estimate:
  ContextSize.UpTo ladder 4096, retry once at 2048 per backend on crash or
  load failure (both attempts recorded), ramCacheMib 0, checkpointsPerSlot 0,
  kvCacheType Q4_0, memoryReserveMib 128 (was default 512),
  memoryCheck Warn explicit, batch/microBatch 256, parallelSlots 1,
  speculative off, DevicePolicy.Only unchanged.
- android:largeHeap=true; probe process raises thread priority to foreground.
- MemAvailable recorded at test start; log and JSON note plainly that
  Faraday/other resident apps reduce MemAvailable and closing them before
  Run test gives the brain more RAM (user choice, not required).
- Kill criteria unchanged (decode >=15 tok/s, TTFT <=2 s @2k, tool accuracy
  vs Faraday, ears, battery); phase-0 line now names the 2B-class primary.
- versionCode 6, pinned signing key unchanged: installs over v5, models and
  token preserved.

## v6 correction (Battles screenshots, 2026-12-12 22:56 EST)

Device care: Memory 5.9/12 GB used (49%), Reserved 1.1 GB, background apps
tiny (largest 255 MB), RAM Plus ON at 12 GB, storage 92% used. ~5 GB is
genuinely free; the throttle is per-process priority/budget, not the phone.
Budget formula verified in SDK bytecode: budget = max(1 MiB,
(ActivityManager.MemoryInfo.availMem - threshold - sideFileBytes)/MiB
- ramCacheMib - memoryReserveMib). It is NOT memoryClass/largeMemoryClass.
MemoryCheck.Warn means the budget does not block the load; probe death is
LMK/native allocation, so priority matters. v6 therefore retries the SAME
Qwen3.5-4B Q4_K_M first with: probe as a foreground service (dataSync type,
ongoing notification) instead of a background :probe process, largeHeap,
memoryReserveMib 128, context ladder 4096->2048, KV Q4_0, batch 256.
ActivityManager.MemoryInfo (availMem/totalMem/threshold/lowMemory) plus
memoryClass/largeMemoryClass/isLowRamDevice are captured at test start and
before every load. mmap: no ModelConfig knob exists in this SDK; the native
llama.cpp build contains llama_mmap (mmap path present, default load mode),
so weights are mmap'd by the runtime and cannot be toggled from Kotlin.
Downsizing happens only if 4B still cannot load/pass in this configuration:
the same Run test then downloads Qwen3.5-2B Q4_K_M and runs the identical
ladder, with both results in one JSON (primary4B + fallback2B).

# Spike v7: stage watchdogs + always-sendable partial results

## v6 device evidence (2026-12-12 23:17 EST, Battles screenshot)

Foreground probe worked: CPU load succeeded, sanity 0/1/2 ran, then the run
sat at `backend:Cpu:cpu-decode` with no progress and no way to send partial
logs. Breadcrumb timestamps in the screenshot: CPU load stage start
1797134830929, sanity:0 at +51 s (load duration), sanity:1 at +64 s,
sanity:2 at +56 s, cpu-decode at +41 s. Each 32-token sanity generation took
roughly a minute on CPU (prefill + decode), so the 400-token CPU decode
could not finish inside the old 12-minute whole-probe watchdog. It was
glacial, not necessarily hung — but indistinguishable from a freeze, which
is the defect. Contributing: decode had no temperature pin, no progress
logging, and the native log's `special_eos_id is not in special_eog_ids`
warning means the model's stop token may never terminate generation, making
maxTokens the only stop. Thread count is not exposed by this SDK's
ModelConfig (no threads field used anywhere in the spike); batch/microBatch
256 retained from v6.

## v7 changes

- Per-stage watchdog (StageLimits): estimate 90 s, sanity 180 s each,
  cpu-decode 180 s, sustained 300 s, ttft 240 s, tool 180 s each, load
  240 s, embedder 180 s, ears 60 s; downloads exempt (network, progress
  logged). The probe process polls its breadcrumb stage clock every 2 s; on
  expiry it writes a timeout result (stage, elapsed, limit, breadcrumbs,
  native log tail), marks the breadcrumb, and kills itself so the ladder
  continues. The main process enforces the same limit + 45 s grace as a
  backstop (stopService + killBackgroundProcesses) and records the timeout
  entry itself. Ears wrapped in a 60 s timeout in the main process.
- Partial results always sendable: Send result is enabled at all times,
  including mid-run. Result JSON autosaves (SharedPreferences + filesDir
  last-result.json) after embedder control, after every backend, after deep
  checks, after ears, and on any exception. Export always builds fresh from
  whatever exists: partial flag, testRunning, current run state/stage,
  UI log tail, probe-partial-*.json and probe-evidence-*.json files,
  breadcrumbs, native log tail. Probe also writes probe-partial-<backend>.json
  after sanity and after cpu-decode.
- Decode caps: CPU decode 400 -> 64 tokens at temperature 0 with progress
  logged every 10 s (chars + elapsed); sustained 600 -> 256; tool cases
  256 -> 128. Finish reason, wall time, TTFT, and token counts recorded per
  sanity/decode so an EOS-stop failure is visible in evidence.
- Foreground-service probe, largeHeap, 4B-first ladder with 2B fallback,
  kill criteria, and pinned signing unchanged. versionCode 7; installs
  over v6, models/token preserved.

# Spike v8: GPU/NPU first, CPU last, no wasteful retry

## v7 device evidence (2026-12-12 23:38 EST, Battles partial export)

Partial export worked mid-run. CPU 4B: sanity all PASS correct (BANANA/42/
Green), TTFT ~22 s per sanity, decode glacial (35 chars in 164 s),
cpu-decode stage-timeout fired correctly at 180 s — then the context-2048
memory-ladder retry re-ran the whole CPU sanity suite, wasting ~5 min
re-proving a settled verdict. CPU: correct but ~100x too slow; kill
criteria (decode >=15 tok/s, TTFT <=2 s) fail. MemAvailable at start
4.12 GB, availMem 4.22 GB of 11.65 GB total, lowMemory=false.

## v8 changes

- Ladder reordered GPU -> NPU -> CPU-last (LadderLogic.ORDER). CPU is
  probed only if GPU and NPU both fail sanity; if either passes, CPU is
  skipped and the skip is recorded (`cpuSkipped`). Goal: GPU/NPU verdict
  fast, without ~8 min of CPU glacial decode in front of it.
- Single attempt once sanity has run: no context-2048 retry and no sanity
  re-run when sanityChecks exist or sanityPassed (pass or wrong-output
  fail). Context retry remains only for crash/load failure before sanity.
- Sanity evidence survives a later stage timeout: probe-partial-<kind>.json
  (sanityChecks, sanityPassed, cpuDecodeTokPerSec) is merged into both the
  probe watchdog timeout result and the main-process crash entry, so a
  cpu-decode timeout after PASS no longer looks like a pre-sanity crash.
  Stale partials are deleted before each probe launch.
- Sanity stage limit 180 s -> 90 s each (v7 CPU sanity ran 42-65 s each;
  a backend needing >90 s for a 32-token answer fails TTFT regardless).
- Watchdogs, always-sendable partial export, foreground probe, largeHeap,
  4B-first with automatic 2B fallback, kill criteria, and pinned signing
  unchanged. versionCode 8; installs over v7, models/token preserved.
- Stop test button (added to v8 before Battles's run): enabled only while a
  test runs; tap stops the foreground probe service, kills background
  processes (the :probe process dies immediately, not at its watchdog
  limit), cancels the test coroutine, autosaves partials, records
  `test:stopped-by-user`, and re-enables Run/Send. Cancellation is rethrown
  through ensureModel (no download retry) and the ears stage (not recorded
  as an ASR failure); download progress callbacks abort on cancel. Partial
  results remain sendable after stopping.

# Spike v9: root-cause matrix — Battles ran plain llama.cpp 4B fine

## Question (Battles, 2026-12-12 23:53 EST)

He has run llama.cpp GGUF 4B models on this Fold 6 successfully. Our
SDK-wrapped version: CPU TTFT ~22 s / decode glacial, GPU crash at first
sanity generation, NPU crash at estimate. Something in OUR configuration
differs from plain llama.cpp.

## Evidence

- SDK is llamabro 2.4.0-alpha (llama.cpp b13151). GPU backend is
  llamabro-opencl (Adreno OpenCL, not Vulkan); NPU is llamabro-hexagon
  (HTP, v75 lib ships). Upstream tested hardware is only OnePlus 13
  (Snapdragon 8 Elite, Hexagon v79, Adreno 830); Hexagon v75 / Adreno 750
  ship untested.
- Qwen3.5 is hybrid Gated DeltaNet (3 of 4 layers recurrent) + full
  attention, arch `qwen35`, vocab 248,320 — not a conventional transformer
  like the Qwen2.5/Llama/Gemma GGUFs plain llama.cpp runs commonly.
  Upstream llama.cpp nevertheless has GDN kernels on CPU, OpenCL
  (tested on Adreno 750 with Qwen3.5-4B Q4_0, ~9 tok/s generation) and
  Hexagon; Qwen3.5-2B Q4_0 CPU measured 205 tok/s prefill / 30.7 tok/s
  decode on Snapdragon 8 Gen 3 with 6 threads. So ~0.2 tok/s CPU is
  anomalous, not architecture destiny.
- Our v6-v8 config deviated from plain llama.cpp: `kvCacheType=Q4_0`
  (quantized KV forces Flash Attention on, bypassing llama.cpp's
  backend-support probe — prime suspect for GPU crash / CPU pathology on
  untested chips), batch/microBatch 256 (SDK default 512), threads unset.
  Thinking is off by template default; sanity prompts are tiny, no tools.
- Hexagon v75 has a documented Qwen3.5 host-buffer correctness bug
  upstream (GGML_HEXAGON_HOSTBUF=0 fixes garbage output); estimate crash
  may be SDK fit logic, not HTP kernels. Not exposed by SDK config.

## v9 decisive matrix

Run test now: (1) known-good control Qwen2.5-3B-Instruct Q4_K_M
(bartowski, 1,929,903,264 B, sha256 9c9f56a3…f94) — conventional arch,
same quant family; (2) Qwen3.5-4B Q4_K_M. Both under plain-llama.cpp
config: threads=6, batch/microBatch=512, KV F16 by omission (no
kvCacheType), context UpTo(4096), speculative off, DevicePolicy.Only.
CPU always probed; 32-token decode measured on every backend; full
timings (prompt/predicted tokens, prompt/predicted rates, cached) in
export; native log at Debug.
Interpretation: control fast + Qwen3.5 slow/crash = arch/backend issue;
both slow/crash = harness/SDK/device issue; Qwen3.5 fixed by config =
kv-Q4_0/FA was the poison.

## Result export is a file (Battles directive)

Send result writes `llama-bro-spike-v9-result-<yyyyMMdd-HHmmss>.json`
to cache/exports and shares it via FileProvider + Android share sheet
(application/json, grant-read). No copy-paste text. Works mid-run /
partial, same as v7/v8.

# Spike v10: test keeps running when Battles leaves the app

## Directive and root cause (2026-12-13)

Battles: the test must keep running correctly if he leaves the app;
downloads currently fail when leaving. Root cause: the whole run lived in
MainActivity's coroutine scope with only FLAG_KEEP_SCREEN_ON. Leaving the
app made the process cached/background: downloads stalled or the process
was killed, and run state (progress, lastDiag, log) was activity memory.
Only the brain probes were foreground services.

## v10 changes

- Whole run in TestService, a foreground service (dataSync|microphone
  types, microphone-type refusal falls back to dataSync so downloads/brain
  still run). Ongoing notification shows live stage + overall % and, during
  downloads, file % + MB; tap opens the app, Stop action stops the test.
  Manual More-options model downloads use the same service.
- Partial wake lock (4 h cap, released on finish/stop) + best-effort Wi-Fi
  lock held for the run: screen-off/app-switching does not stall downloads
  or probes.
- Persisted TestState (running/stage/detail/pct/awaitingEars/outcome +
  5 s heartbeat), persisted test log, and diag/ASR results in preferences.
  Returning to the app renders live progress or the finished verdict from
  disk; Send result builds the JSON export entirely from persisted state,
  so partial export works mid-run, after returning, and after process
  death. A running state with a dead heartbeat reads as interrupted with
  resume instructions instead of pretending to run.
- START_STICKY: if the process is killed anyway, the system restarts the
  service and the run resumes (downloads Range-resume; brain checks restart
  with partials already saved). If foreground restart is refused, state is
  marked interrupted and Run test resumes the downloads.
- Downloader hardened: .part fsynced as it grows (trustworthy resume point
  after process death); truncated stream/network failure KEEPS the .part
  file (v9 deleted it, discarding gigabytes); .part deleted only when bytes
  are proven wrong (oversize, invalid resume range, SHA-256 mismatch);
  HTTP 416 with complete-size .part verifies/finalizes; Content-Range total
  checked against pinned size; relative redirects resolved; cancellation
  aborts promptly keeping .part. ensureModel: 3 attempts with backoff,
  resuming between attempts. Range resume + pinned size/SHA-256 verify
  unchanged in principle.
- Ears stage waits for Battles: if the brain matrix finishes while he is
  away, the service posts an alert ("open the app to read one sentence")
  and waits (30 min cap, then ears recorded skipped-user-away) instead of
  recording silence. Returning to the app releases it immediately.
- Unchanged: v9 matrix/config (Qwen2.5-3B control then Qwen3.5-4B, plain
  llama.cpp threads=6 batch=512 KV F16), watchdogs, Stop button, JSON file
  export via share sheet (now llama-bro-spike-v10-result-<timestamp>.json),
  pinned signing. versionCode 10; installs over v9, models/token preserved.

## v12 result recovery (2026-12-13)
V11 export of Battles's completed V10 run had brainDiagnostics/asrCheck
"not run" with only partialProbeFiles, despite breadcrumbs proving
deep:Npu tool checks, ears-asr and test:done all completed. Root cause:
main diagnostics persisted ONLY in SharedPreferences (multi-MB JSON,
commit can silently fail / be cleared by a later run start), and the
export never included last-result.json or probe-{phase}-{kind}-{stamp}.json
result files — only probe-partial-*/probe-evidence-*. Fix: diagnostics
also persist as diag-latest.json/asr-latest.json files; clearing archives
to archive-<stamp>-*.json instead of destroying; Send result exports
EVERYTHING saved verbatim (all filesDir JSON/log/txt, all prefs except
hfToken, full test log) to Downloads, no share sheet. Installing v12 over
v11 preserves the saved V10 run; Send result recovers it without re-running.
