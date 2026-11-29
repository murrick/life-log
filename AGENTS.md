# LifeLog — engineering instructions for Codex

## Scope and workflow
- Work only on the assigned task and branch; read the current instructions and inspect the repository before changing code.
- Keep `master` as the upstream baseline. Develop on `develop/0.1.0` unless explicitly assigned another branch. Original baseline commit: `2b7392908ff89636ea05a5e6cb1a4a8b3568e65b` (Good Echo 2.0.0).
- Make small, reviewable, independently verifiable changes. Do not start the next task, merge into master, rewrite history, force-push, or upgrade dependencies/toolchains without approval. Preserve existing behavior unless the task explicitly changes it.
- Treat the current LifeLog specification (v0.2 at time of writing) as the architectural source of truth: https://docs.google.com/document/d/1OzwEzSC_eBCFkvxOjAgibIcqPkCAcNlCMkAEAIJcfhg . If unavailable, use only the requirements explicitly provided in the task and this file; report conflicts or gaps rather than inventing requirements.
- Preserve GPL licensing, copyright and upstream attribution. Do not commit credentials, private recordings, personal geofences, real user communication data, signing keys, local SDK paths or generated artifacts.

## Technical baseline
- Existing Java Android project; preserve Java and Gradle wrapper (8.11.1), AGP 8.10.1, JDK 17, compile/target SDK 34 and min SDK 30 unless an approved task requires changes.
- Use `./gradlew assembleDebug` and available tests. Do not claim tests ran or passed unless actually executed. Physical-device checks must be reported separately from automated tests. Keep the existing app functional at every step.
- Do not use global Java changes that interfere with other projects. Document missing SDK/JDK components or build limitations.

## Architecture and privacy constraints
- L0 Capture and L1 Event Detection run locally and work without a network. L0 uses bounded RAM buffering; EVENT/BUFFER do not persist a continuous stream. Only policy-authorized candidates are retained or transmitted. CONTINUOUS is an explicitly enabled exception.
- Define a common AudioSourceProvider contract before introducing new sources. Planned providers: InternalMicProvider, BluetoothMicProvider, WiredAudioProvider, FileProvider. Prioritize internal mic and user-selected file input for the first beta. Preserve source/timing information and explicit error/discontinuity handling. No silent fallback to unauthorized sources.
- L2 semantic analysis and Life Event Store are infrastructure components; their deployment and protocols remain open. No vendor lock-in, premature remote service implementation or mandatory cloud connection.
- Keep Android Permissions separate from LifeLog Policies. Both must authorize access; registration, content, persistence and transmission are separately controlled per source. Fail closed on unknown or conflicting context, permission revocation or manual stop. Honor Android microphone restrictions and visible recording indicators; do not bypass operating system restrictions. Never treat a geofence as consent to record other people. Use only synthetic or explicitly authorized test fixtures.
- Context & Policy Engine is separate from the data pipeline; modes OFF, METADATA, BUFFER, EVENT, CONTINUOUS; geo/Wi-Fi/BLE and other context triggers. OFF disables microphone capture and clears prohibited buffered audio.
- Communication Event Provider (calls, SMS, messenger events) is future beta scope, not first beta. No call-content recording. Screen capture and face identification are outside MVP.

## Acceptance and reporting
- For every task report baseline SHA, branch, modified files and why, build/test commands and actual outcomes, artifact path if produced, known limitations, manual acceptance checks, and final commit SHA if committed.
- Do not conceal failed checks or make unrelated fixes. Stop and report blockers, especially if a change requires an architectural decision or expanded scope.
- Initial sequence: B01 baseline build (user verified); B02 application identity; B03 Ogg/Opus container validation/fix; B04 AudioSourceProvider and L0 diagnostics; B05 L1 and FileProvider; B06 Context & Policy Engine; B07 infrastructure design. Only execute the explicitly assigned stage.
