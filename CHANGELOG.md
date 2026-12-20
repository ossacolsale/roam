# Changelog

## Unreleased

## 0.2.0-rc.3 - 2026-12-20

- Keep Android monitoring requested until stopped, suspend outside eligible Wi-Fi coverage, recover after system pauses and request service recreation after process death.
- Use motion and Wi-Fi events to adapt monitoring frequency, and actively recover a lost Wi-Fi association using fresh eligible scans and the existing confirmation policy. Back off failed requests and report monitoring cadence and battery optimization status.

## 0.2.0-rc.2 - 2026-12-19

- Improve Android roaming under power saving with an optional foreground Wi-Fi panel, reserved scans for weak connections and fresh stability checks after a large change in candidate signal.
- Fix empty Android profile lists on devices exposing separate WPA2/WPA3 and Open/OWE rows for a single saved network. Keep conflicting profiles excluded, improve start validation, and distinguish the development app.
- Give Android roaming a bounded scan burst during degradation and candidate validation, show scan freshness and disabled selected profiles, and tolerate brief system-managed disconnections.
- Calibrate Android signal quality from the handset test and shorten High-mode scan intervals within the system quota.

## 0.2.0-rc.1 - 2026-12-17

- Prepare 0.2.0-rc.1 with an experimental arm64 Android app, a shared Rust roaming policy and timestamp-aware scan history.
- Build and verify Android on pull requests and require a signed, checked APK alongside the Linux assets for new releases. Preserve Linux-only retries for v0.1.0 and v0.1.1.
- Pin checkout and artifact actions, migrate NetworkManager to zbus 6, update Rust dependencies flagged by RustSec and test the daemon on a private D-Bus.

## 0.1.1 - 2026-11-17

- Keep only one confirmation dialog open, replace it for a new candidate, and close it after the current Wi-Fi connection recovers.
- Publish a versioned Debian/Ubuntu amd64 package with the Linux release artifacts.
- Validate a private per-user runtime directory for the shared UI and daemon IPC socket, and pin the Rust toolchain action to a reviewed upstream commit while retaining Rust stable.
- Restricted the CI workflow token to read-only repository contents.
- Reorganized agent guidance around selective document consultation, split the monolithic requirements into focused documents, and moved release-workflow requirements to scoped GitHub instructions.
- Improved weak-signal roaming: use a time-spaced rolling median, align Medium and High thresholds with the UI's Weak range, require sustained recovery before restarting the degradation timer, and check/request scans more often while seeking.
- Show “Candidate ready” while a qualified alternative waits for the current connection's dwell time, and display signal percentages for diagnosis.
- Expanded repository guidance with project-specific change, verification, versioning, and release requirements.
- Prepared the GitHub Linux prerelease workflow for tag pushes and manual retries, with separated validation/build/package/publish jobs and archive checks.
- Updated checkout and artifact actions to Node 24, set the GitHub CLI repository explicitly in the publish job, and made missing manual-run tags fail with instructions for creating and pushing the tag.
- Documented the release procedure in the README.
