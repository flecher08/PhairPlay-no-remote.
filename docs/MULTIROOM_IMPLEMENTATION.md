# AirPlay 2 Multi-room Implementation Notes

Date: 2026-12-20

This build keeps the **accessibility and device-admin removals** intact (`PhairPlayAccessibilityService` and `DeviceAdminReceiver` remain absent from `AndroidManifest.xml`) while adding real AirPlay 2 multi-room protocol support based on Shairport Sync and NQPTP.

## What changed

1. **Discovery & capability advertisement (`AirPlayVersion.kt`, `MdnsService.kt`, `InfoResponder.kt`, `RtspHandler.kt`)**
   - `_airplay._tcp` and `GET /info` now advertise `srcvers` / `sourceVersion = "377.40.00"` (keeping `_raop._tcp` at `"350.0"`).
   - Added **bit 40 (`SupportsBufferedAudio`)** and **bit 41 (`SupportsPTP`)** to `AIRPLAY_FEATURES` (`0x5A7FFFF7,0x31E` / `0x31E5A7FFFF7L`). Bits 46/47 (HomeKit TLV8 pairing) remain off to avoid breaking existing raw Ed25519 pairing.
   - Added AirPlay 2 group identity TXT records to `_airplay._tcp` (`fex`, `gid`, `igl`, `gcgl`, `pgid`, `pgcgl`, `psi`) and `featuresEx` / `psi` to `GET /info`.

2. **AirPlay 2 PTP `SETUP` and control verbs (`RtspHandler.kt`, `MultiRoomGroup.kt`)**
   - Handled initial AirPlay 2 `SETUP` with `timingProtocol="PTP"` (no `ekey`/`streams`), returning `eventPort`, `timingPort=0`, and `timingPeerInfo`.
   - Handled `SETUP` stream `type=103`, extracting `shk` (32-byte ChaCha20-Poly1305 session key), `audioFormat`, `ct`, and `spf`, and returning `dataPort`, `controlPort`, and `audioBufferSize` (8 MiB).
   - Added thread safety (`@Volatile`), `networkTimeTimelineID`, and 32-bit RTP timestamp wraparound handling to `MultiRoomGroup`.
   - Wired `SETPEERS`/`SETPEERSX`, `SETRATEANCHORTIME`, and `FLUSHBUFFERED` (immediate and deferred) directly into `PtpTransport` and `BufferedAudioServer`.

3. **PTP timing transport (`PtpTransport.kt`, `PtpClock.kt`)**
   - **Mode 1 (`DIRECT_PTP`)**: attempts to bind UDP 319/320 multicast (`224.0.1.129`) and drive `PtpClock` directly (works on rooted / permissive Android builds).
   - **Mode 2 (`BRIDGE`)**: on standard non-rooted Android TV (where UDP ports < 1024 fail with `EACCES`), automatically falls back to lightweight 4-timestamp round-trip probes (`PHRQ` -> `PHRP`) on unprivileged UDP port `3320`.

4. **NQPTP LAN timing bridge for Zorin OS (`tools/nqptp-android-bridge.py`)**
   - Zero-dependency Python 3 script to run on **one** of the Zorin OS PCs that already runs NQPTP.
   - Reads `/dev/shm/nqptp` (version 11) and answers `PHRQ` probes with the active grandmaster clock ID and grandmaster timestamp, allowing a non-rooted Sharp TV to lock to the exact same clock as the Zorin PCs despite different OS boot epochs.

5. **Buffered audio decryption, decoding & sync (`BufferedAudioServer.kt`)**
   - Replaces the accept-only stub with ChaCha20-Poly1305-IETF decryption (using BouncyCastle and the `SETUP` `shk` key, verified against Shairport Sync `ap2_buffered_audio_processor.c`).
   - Supports SSRC detection for `ALAC/44100/S16/2` (via existing `libalac`) and `AAC-LC/44100|48000` (via Android `MediaCodec`).
   - Supports `FLUSHBUFFERED` with 23-bit modular sequence numbers and PTP-scheduled playout (falling back to immediate playout with a log warning if PTP is not yet synchronised).

6. **Unit tests (`BufferedAudioProtocolTest.kt`, `MultiRoomGroupTest.kt`)**
   - Added unit tests for ChaCha20-Poly1305 decryption, AAD tamper rejection, 23-bit sequence wraparound, SSRC lookup, ADTS headers, `PHRP` bridge clock sync, `networkTimeTimelineID`, and 32-bit RTP wraparound.

## How to test on Sharp TV + Zorin PCs

1. Push this project to GitHub (`flecher08/PhairPlay-no-remote`) and download the APK built by **Build PhairPlay Google TV APK**.
2. *(For clock sync on non-rooted TV)* On **one** of your Zorin OS PCs (where `nqptp` is already running), run:
   ```bash
   python3 tools/nqptp-android-bridge.py
   ```
   *(Make sure UDP port 3320 is allowed in the Zorin firewall if `ufw` is enabled: `sudo ufw allow 3320/udp`.)*
3. Install the APK on the Sharp TV and check in Apple Music / Control Center on iPhone/iPad whether the Sharp TV can now be selected **together** with the Zorin AirPlay 2 speakers.
4. Keep the previous working APK handy so you can roll back if anything regresses.
