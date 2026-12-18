<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="./assets/logo-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="./assets/logo-light.svg">
    <img src="./assets/logo.svg" alt="Meow for Android" width="128">
  </picture>
</div>

# Meow for Android

A graphical Android client powered by the Rust [meow-rs](https://github.com/meow-rs/meow-rs) core (based on [ClashForAndroid](https://github.com/Kr328/ClashForAndroid)).

[Releases](https://github.com/amikiray/MeowForAndroid/releases)

## Features

- **Pure Rust Core (`libbridge.so`)**: Integrates `meow-rs` and `meow-lwip` directly over JNI without Go/CGo runtime overhead.
- **Outbound Protocols**:
  - Shadowsocks (including SIP003 plugins: `obfs`, `v2ray-plugin`, `shadow-tls`, `restls`, `jls`, `gost-plugin`)
  - VLESS (Reality, XTLS Vision, post-quantum `vless-encryption`), VMess, Trojan, Snell
  - Hysteria2, AnyTLS, WireGuard, MASQUE, TrustTunnel (HTTP/2 & HTTP/3)
  - HTTP, SOCKS5, ECH TLS tunnel, Mux, KCPTun
- **TUN & Proxy Mode**:
  - Android `VpnService` TUN data plane powered by `meow-lwip` with in-process UDP/TCP DNS hijacking (DoH, DoT, DoQ, Fake-IP)
  - Local HTTP / SOCKS5 / Mixed inbound listeners (`port`, `socks-port`, `mixed-port`, `allow-lan`)
- **Routing & Profiles**:
  - Clash / Mihomo YAML configurations, proxy/rule providers, GeoIP MMDB sideloading
  - Per-app UID / `PROCESS-NAME` matching and Access Control (allowlist / denylist)
  - Deep-link subscription import via `meow://` and `clash://` URL schemes

> Desktop-only fields (`interface-name`, `external-controller*`, `external-ui*`, `redir-port`, `tproxy-port`, `tun`, `experimental`, `listeners`) are automatically stripped or managed by Android.

## Requirements

- **Android**: 5.0+ (API 21 minimum), targets Android 14 (API 34)
- **Architecture**: 64-bit only (`arm64-v8a`, `x86_64`)

## Build

1. Install prerequisites:
   - **JDK 17**
   - **Android SDK** (`platforms;android-34`, `build-tools;30.0.3`, **NDK 27**, **CMake 3.x** such as `cmake;3.22.1`)
   - **Rust** toolchain (`>= 1.91`) with Android 64-bit targets:

     ```bash
     rustup target add aarch64-linux-android x86_64-linux-android
     ```

2. Create `local.properties` in the project root:

   ```properties
   sdk.dir=/path/to/android-sdk
   ```

3. *(Optional, for release signing)* Create `signing.properties` in the project root:

   ```properties
   keystore.path=/path/to/keystore/file
   keystore.password=<keystore password>
   key.alias=<key alias>
   key.password=<key password>
   ```

4. Run Rust bridge unit tests:

   ```bash
   cargo test --manifest-path core/src/main/rust/bridge/Cargo.toml
   ```

5. Build release APKs:

   ```bash
   ./gradlew app:assembleFossRelease
   ```

   For faster single-ABI local builds, pass `-PTARGET_ABI=arm64-v8a` (or `x86_64`). Note that Gradle ABI splits still package both APKs, but only the requested ABI's APK contains `libbridge.so`:

   ```bash
   ./gradlew app:assembleFossRelease -PTARGET_ABI=arm64-v8a
   ```

6. Pick `meow-<version>-foss-<arch>-release.apk` (or `meow-<version>-foss-<arch>-release-unsigned.apk` when `signing.properties` is not configured) from `app/build/outputs/apk/foss/release/`.

## License

Licensed under the [GNU General Public License v3.0](./LICENSE). See [NOTICE](./NOTICE) for third-party attributions.

## Privacy Policy

See [PRIVACY_POLICY.md](./PRIVACY_POLICY.md).

## Acknowledgements

- [meow-rs](https://github.com/meow-rs/meow-rs) — Rust proxy kernel and lwIP netstack
- [ClashForAndroid](https://github.com/Kr328/ClashForAndroid) — Original Android UI and service architecture
