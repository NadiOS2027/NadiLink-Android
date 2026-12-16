# Link to Nadi OS — Android (`连接到 Nadi OS`)

Android companion application and unified in-process Rust-JNI engine for **Link to Nadi OS** (protocol v2, `org.nadios.link`).

## Architecture: Unified Single-Engine + 3-Tier Decoupled Model

The shared Rust protocol, cryptography, discovery, and streaming mTLS core (`nadi-link-core` + `nadi-link-jni`) runs **in-process** inside the Android foreground service (`LinkForegroundService`). No external daemon binary or Magisk/KernelSU module is required.

1. **Tier 0 — Universal Non-Root Android** (`minSdk 31` / Android 12+)
   - Ed25519 identity + TOFU SAS 6-digit pairing + pinned mTLS (`PROTOCOL_VERSION = 2`, UDP `45886` multicast `239.255.77.89`, mTLS TCP `45887`).
   - QR code scanner (`nadi-link://pair?v=2&...`) using Camera2 + ZXing and manual `IP:Port` pairing.
   - **No silent background clipboard sync** — explicit user-controlled **bidirectional Quick Settings Tiles** (`Send Clipboard` / `推送剪贴板` and `Pull Clipboard` / `拉取剪贴板`) plus in-app Push/Pull buttons.
   - Standard Android Share Sheet target (`ShareReceiveActivity`) for sending one or multiple files/text directly to paired Nadi OS PCs.
   - Automatic reception of desktop files into `Downloads/Nadi Link` via `MediaStore`.

2. **Tier 1 — Generic Root Extensions (Optional)**
   - Detects `su` availability asynchronously.
   - Opt-in (`allow_root_shell = false` by default) remote root shell execution (`POST /v2/root/exec`) with execution timeout bounds, output caps, local audit log, and instant user notification.

3. **Tier 2 — ColorOS Resilience Layer (Optional)**
   - Isolated **OShare Hook** (`com.coloros.oshare` only) via LSPosed API 102 (`OShareHookInstaller` + `OShareLanRuntime`) injecting online paired Nadi OS PCs directly into native OPPO Share (`OShareBridgeProvider`).
   - **Fluid Cloud Live Updates** (`FluidCloudController` / `FluidCloudProvider`) on Android 16+ / ColorOS with graceful fallback to standard Android notifications elsewhere.
   - SystemUI two-finger swipe gestures are **intentionally omitted**.

## Building

Inside the Nix development shell (or with JDK 17, Android SDK 36, NDK 27, `rustup`, and `cargo-ndk` installed):

```bash
nix develop --impure
rustup target add aarch64-linux-android
./scripts/build-apk.sh
```

The debug APK is generated at `android/app/build/outputs/apk/debug/app-debug.apk`.
