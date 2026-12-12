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
