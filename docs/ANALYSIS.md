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
