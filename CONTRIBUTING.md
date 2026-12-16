# Contributing to Link to Nadi OS (Android)

Contributions to **Link to Nadi OS** (`NadiLink-Android`) are welcome!

## Compatibility & Architecture Rules

1. **Protocol Compatibility**: `rust/nadi-link-core` shares protocol v2 (`PROTOCOL_VERSION = 2`, mTLS TCP `45887`, UDP discovery `45886`) with `veyra-link` in [`NadiOS2027/Veyra`](https://github.com/NadiOS2027/Veyra). Wire format or certificate/TOFU SAS changes must stay synchronized across both repositories.
2. **Tier 0 Always Works Without Root**: Core pairing, discovery, Share Sheet transfers, Quick Settings Tiles, and `MediaStore` reception must remain fully functional on standard non-root Android 12+ (`minSdk 31`). Root / ColorOS features belong strictly in optional tiers behind explicit runtime opt-in.
3. **Verification**: Run `./scripts/build-apk.sh` (Rust workspace tests + `cargo-ndk` `arm64-v8a` build + Android JUnit tests + `assembleDebug`) before submitting changes. Never commit `.apk`, `.so`, `.zip`, or signing keystores.
