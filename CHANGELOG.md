# Changelog

## v1.3 - 2026-12-18

- Moved the loopback TCP bridge listener into the Shizuku UserService process
- Set `daemon(true)` so the bridge survives Android app process freezes and death
- Added a foreground `BridgeService` for notification and lifecycle management
- Added automatic Doze whitelist, background-run appops and active standby bucket setup
- Added AIDL methods `startBridge` / `stopBridge`
- Added binary upload endpoint with path allowlist and chmod support
- Added `ping`, `exec --json`, `exec --timeout`, stdin scripts and `upload` to `tools/shizuku`
- Added automatic metadata write to `/sdcard/Download/DSH-Go/shizuku-bridge.json`
- Added boot receiver and binder listeners for reconnection
- Documented the dsh-go full-automation / temporary-root workflow and added a direct release download section

## v1.2 - 2026-12-18

- Added self keep-alive setup through the Shizuku shell
- Added foreground service improvements while diagnosing HyperOS background freezing

## v1.1 - 2026-12-18

- Added local TCP bridge on `127.0.0.1` with random token authentication
- Added structured JSON execution and binary upload endpoints
- Added `tools/shizuku` Python client

## v1.0 - 2026-12-18

- Initial Shizuku Console app
- Added Shizuku permission flow and UserService AIDL command execution
- Added manual command console UI
