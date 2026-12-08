[English](README.en.md) · [简体中文](README.md)

# NXLink v3.0 · Local-First Android ↔ macOS Sync

**Zero-cloud, no-login, offline-capable sync between Android 10–16 (including HarmonyOS 2–4.2) and Apple Silicon Macs (macOS 13.0+): bidirectional clipboard, lightweight OTP notification sync, and fast multi-channel file transfer.**

---

## Highlights (v3.0)

- **Broad Native Support**:
  - Android: `minSdk 29` (Android 10–16 & HarmonyOS 2–4.2; excludes HarmonyOS NEXT 5.0+), shipping `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64`.
  - macOS: Native Swift 6 + AppKit (`macOS 13.0+`, Apple Silicon M1–M6+), built into the menu bar app `Lainux`.
- **6-Digit PIN Pairing & Visual Security Fingerprint**:
  - Pair via QR code or a 6-digit numeric PIN (deterministic HKDF-SHA256 derivation), backward compatible with 32-byte Base64 master keys.
  - Both ends display matching pair fingerprints (`NNN NNN · XXXX-XXXX`) and session fingerprints backed by X25519 PFS + ChaCha20-Poly1305 AEAD.
- **Bidirectional Clipboard (Zero-Permission + Optional Shizuku)**:
  - **Mac → Phone**: Automatic background text and image sync.
  - **Phone → Mac**: Works out of the box without special permissions via text-selection action (`ACTION_PROCESS_TEXT`), notification action, or Quick Settings tile; upgrades automatically to hands-free background sync when Shizuku is granted.
  - **Traceable & Echo-Free**: Incoming clips are stored in Lainux clipboard history with source device tags and SHA-256 echo suppression.
- **Lightweight Notification & OTP Sync (`0x0A`)**:
  - Off by default with zero overhead; when enabled, forwards OTP-matched or whitelisted notifications over encrypted frames straight to macOS Notification Center with a one-tap copy-code action.
- **3-Tier Transport Split & Hotspot Negotiation**:
  - **BLE 5.0**: Control plane, clipboard text, and lightweight `0x0A` notifications (offline fallback only).
  - **Wi-Fi / Hotspot / Tailscale TCP**: Regular images and files with concurrent IPv4 candidate racing, iPhone Personal Hotspot AP-isolation diagnostics, and automatic re-probing (never permanently locked into BLE).
  - **USB ADB SmartSocket (`127.0.0.1:5037`)**: High-speed large/batch transfers (25–35 MB/s), bypassing AP isolation with mid-transfer hot-plug switching and mandatory SHA-256 verification.

---

## Quick Start

1. **macOS**: Open `Lainux` in the menu bar → enable Phone Sync → open the Phone Link panel to view the 6-digit PIN or QR code.
2. **Android**: Open `NXLink` → tap Pair to enter the 6-digit PIN or scan the QR code → verify the matching visual fingerprint on both screens.
3. **Optional OTP Sync**: Enable Notification Sync in `NXLink` and grant Notification Access to receive verification codes in macOS Notification Center.
4. **File Transfer**:
   - **Phone → Mac**: Send from `NXLink` or the Android Share sheet; files land in `~/Downloads/NXLink` and reveal in Finder.
   - **Mac → Phone**: Use Finder Quick Action or drag files into the Phone Link panel; media saves to `DCIM/NXLink`.

---

## Build & Test

### Android
```bash
cd NXLinkAndroid
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### macOS (Lainux Integration)
```bash
cd /path/to/lainux
bash src/scripts/build.sh
src/build/Lainux.app/Contents/MacOS/Lainux --self-test
```

---

## Documentation

- [Project Map](MAP.md)
- [Architecture & Protocol Spec v3.0](docs/architecture/ARCHITECTURE.md)
- [Product Requirements PRD v3.0](docs/product/PRD.md)
- [Architecture Decision Record ADR-001](docs/decisions/proposed/ADR-001-sync-core-and-transport.md)
- [Security Model](docs/SECURITY.md)
- [First-Hand Competitor Research (5 Samples)](docs/ref/competitor-research-handwritten-5.md)

---

## Companion Ecosystem

NXLink pairs with **[1124](https://github.com/Malpaca33/1124)** (native Apple Silicon BLE voice input + 14-key remote mapper) to form a local-first, zero-cloud macOS proximity toolkit.

---

## Contributing

Contributions are welcome in [Issues](https://github.com/Malpaca33/NXLink/issues) and PRs, especially around cross-platform BLE L2CAP CoC throughput tuning, hotspot/AP-isolation edge cases, and Android ROM background persistence tests.
