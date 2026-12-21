# RideLink — Offline Helmet Intercom for Android

Cardo/Sena-style voice intercom that works **without internet or cloud services**. Riders talk over a
local Wi-Fi LAN, a phone hotspot (star relay), or Bluetooth Classic RFCOMM, with a real-time voice DSP
chain tuned for helmet noise.

- **Kotlin + Jetpack Compose (Material 3)** — dark, high-contrast, glove-friendly UI
- **MVVM** — `IntercomViewModel` → `IntercomController` (owned by `Application`) → `AudioEngine` + `IntercomTransport`
- **minSdk 26 (Android 8.0)**, compile/target SDK 36
- **16 kHz mono PCM16, 20 ms frames** (128 kbit/s per talker)
- **v1.1 — Pillion 1-to-1 first:** default two-up mode for driver + pillion 0.5–1 m apart, with a
  direct unicast fast path and tight 20–40 ms jitter target in Saigon traffic
- **Vendored native RNNoise v0.2** (JNI/NDK, `arm64-v8a` + `armeabi-v7a` NEON) with a clear-log
  Kotlin fallback when the `.so` is absent
- **Saigon-tuned DSP:** 24 dB/oct wind HPF, RNNoise wet/dry + 180–280 ms VAD hangover, same-bike
  bleed guard, presence lift, 2.5–4.5 kHz horn tamer, auto leveler, −1.0 dBFS brickwall limiter and
  optional subtle sidetone

---

## 1. Architecture

```
┌─────────────────────────────── MainActivity (Compose) ───────────────────────────────┐
│  PermissionGate → MainScreen (session, transport, meters, talk dial, riders, DSP)      │
│  onKeyDown/onKeyUp: Volume Up/Down = PTT / latch while app is on screen                │
└───────────────────────────────────────┬──────────────────────────────────────────────┘
                                        │ Intents
                         IntercomViewModel │ collects StateFlow
                                        ▼
                 IntercomForegroundService (FGS microphone|connectedDevice)
                   • persistent notification (Mute / End)
                   • PARTIAL_WAKE_LOCK + WifiLock + MulticastLock
                   • platform MediaSession → headset media key = PTT/latch (screen off)
                                        │ commands
                                        ▼
                              IntercomController (Application scope)
                    uiState: StateFlow<IntercomUiState>   metrics: StateFlow<AudioMetrics>
                    owns AudioEngine + IntercomTransport + AudioCuePlayer + PrefsStore
                      │                                         │
        ┌─────────────▼──────────────┐            ┌─────────────▼──────────────────────┐
        │  AudioEngine               │◄───────────│  IntercomTransport (pluggable)      │
        │  capture thread (URGENT)   │ frames     │  WifiLanTransport                   │
        │  AudioRecord VOICE_COMM    │            │   NSD + UDP beacon discovery        │
        │   → AudioProcessorChain TX │            │   TCP control (47801)               │
        │  playback thread (URGENT)  │            │   UDP audio (47800) + relay         │
        │   per-peer JitterBuffer    │            │  BluetoothRfcommTransport           │
        │   → mix → RX limiter       │            │   secure RFCOMM + auto-reconnect    │
        │   → AudioTrack LOW_LATENCY │            └─────────────────────────────────────┘
        └────────────────────────────┘
```

### Package / module layout (single `:app` Gradle module)

```
app/src/main/java/com/ridelink/intercom/
├── RideLinkApp.kt                     Application-scoped controller
├── MainActivity.kt                    Edge-to-edge Compose host + hardware volume PTT keys
├── audio/
│   ├── AudioSpec.kt                   16 kHz / 20 ms / 320 samples / 640 bytes constants
│   ├── AudioEngine.kt                 AudioRecord/AudioTrack, threads, AEC/NS, RX mixer
│   ├── AudioRouteController.kt        Audio focus, MODE_IN_COMMUNICATION, BT SCO/LE/wired/USB/speaker
│   ├── AudioCuePlayer.kt              Quiet ToneGenerator cues
│   ├── AudioMetrics.kt                TalkMode, MicControl, telemetry, route state
│   ├── NoiseSuppressorPlugin.kt       Legacy software NS hook (RNNoise lives in dsp/)
│   └── dsp/
│       ├── DspConfig.kt               Tuning snapshot, SidetoneMode, sanitizer, 4 presets
│       ├── DspMath.kt                 dB/time-coefficient helpers
│       ├── HighPassFilter.kt          2nd/4th-order Butterworth high-pass (12/24 dB per octave)
│       ├── NoiseGate.kt               Sample-accurate VAD/gate (auto + forced open/closed)
│       ├── VadHangover.kt             Strict 180–280 ms RNNoise VAD hangover timer
│       ├── BleedGuard.kt              Same-bike half-duplex bleed policy + gain smoothing
│       ├── PeakingEq.kt               Presence peaking EQ biquad (~2.4 kHz)
│       ├── HarshnessTamer.kt          Dynamic 2.5–4.5 kHz horn / harshness tamer
│       ├── Leveler.kt                 Slow driver/pillion loudness leveler
│       ├── Compressor.kt              Peak detector, static curve, attack/release, make-up
│       ├── Limiter.kt                 Soft-knee tanh brickwall + hard clamp
│       ├── RnnoiseProcessor.kt        JNI wrapper + RnnoiseBackend + graceful fallback
│       ├── Rnnoise48kAdapter.kt       16/24/48 kHz → 48 kHz / 480-sample framing, wet/dry, VAD
│       └── AudioProcessorChain.kt     TX/RX chain, telemetry, zero-allocation per frame
├── (native) app/src/main/cpp/
│   ├── CMakeLists.txt                 ridelink_rnnoise target, -O3, NEON on armeabi-v7a
│   ├── rnnoise_jni.cpp                nativeCreate/Destroy/Reset/Process, ±32768 scaling
│   └── rnnoise/                       Vendored xiph/rnnoise v0.2 (BSD-3) + default model
├── transport/
│   ├── TransportModels.kt             IntercomTransport, TransportMode, PeerInfo, events
│   ├── WireProtocol.kt                Audio datagrams, beacons, control messages, TCP/RFCOMM framing
│   ├── JitterBuffer.kt                Adaptive per-peer jitter buffer (fixed ring, no alloc)
│   ├── WifiLanTransport.kt            Wi-Fi LAN mesh + hotspot relay host
│   ├── NsdDiscovery.kt                NSD/mDNS advertise + serialized resolution
│   └── BluetoothRfcommTransport.kt    RFCOMM host/client, queues, reconnect loop
├── service/
│   ├── IntercomController.kt          Session orchestration + command API
│   ├── IntercomForegroundService.kt   FGS, notification, locks, MediaSession
│   ├── IntercomState.kt               UI state, SessionMode (Pillion/Group), diagnostics
│   └── PrefsStore.kt                  Node UUID, rider, session mode, v2 DSP migration
├── permissions/PermissionUtils.kt     Runtime permission groups/reasons
└── ui/
    ├── PermissionsScreen.kt           Onboarding + auto request flow
    ├── MainScreen.kt                  Dashboard, meters, talk dial, peer cards, BT panel
    ├── DspSettingsSheet.kt            Presets + live sliders + session toggles
    ├── IntercomViewModel.kt           MVVM adapter
    ├── IntercomFormat.kt              dB/percent formatting
    ├── components/Common.kt           Panel, chips, mode pills, level meter
    └── theme/Theme.kt                 Dark high-contrast color scheme + typography

app/src/test/java/com/ridelink/intercom/
├── audio/dsp/
│   ├── DspChainTest.kt                11 tests: legacy DSP math, limiter ceiling, robustness
│   ├── PillionDspTest.kt              13 tests: VAD hangover, bleed guard, HPF order, tamer,
│   │                                          presence, leveler, BT SCO, Saigon ceiling
│   └── RnnoiseAdapterTest.kt          12 tests: framing/resampling, wet/dry, NaN/Inf,
│                                              VAD clamp, JNI-absent fallback, backend failure
└── transport/
    ├── WireProtocolTest.kt            11 tests: codecs, framing, malformed input
    ├── JitterBufferTest.kt            13 tests: order, loss, adaptation, codec→buffer flow
    └── PillionJitterBufferTest.kt      5 tests: 20–40 ms target, 40-frame decay, 4 ms fade
```

---

## 2. Transport layer

`IntercomTransport` is the pluggable boundary:

```kotlin
interface IntercomTransport {
    val mode: TransportMode
    val events: Flow<TransportEvent>
    fun start(scope: CoroutineScope, config: TransportConfig, sink: IncomingAudioSink)
    fun stop()
    fun sendAudio(samples: ShortArray, count: Int, flags: Int)   // audio capture thread
    fun sendTalkState(talking: Boolean)
    fun sendMuteState(muted: Boolean)
    // Bluetooth-only hooks: startListening(), connectToDevice(), bondedDevices()
}
```

### Wi-Fi LAN / Hotspot (`WifiLanTransport`)

| Plane | Socket | Purpose |
|---|---|---|
| Discovery | UDP **47802** broadcast + unicast reply | Beacon every 1.2 s to `255.255.255.255` and every interface subnet broadcast |
| Discovery | NSD/mDNS `_ridelink._udp.` | Optional rendezvous on router LANs; TXT `id`, `name`, `relay` |
| Control | TCP **47801** | HELLO (join), PING/PONG, TALK_STATE, MUTE_STATE, PEER_JOINED/LEFT, BYE |
| Audio | UDP **47800** | PCM frames, 30-byte header |

- **Duplicate-free sessions:** the lexicographically lower node UUID always dials the higher one;
  a canonical-connection check resolves rare simultaneous handshakes.
- **NAT-free routing:** UDP audio goes directly to each peer's IP/audio port learned from the beacon.
- **Wi-Fi LAN mode:** full mesh; every node sends audio to every peer.
- **Hotspot Host mode:** this node is the relay. Clients discover the host by beacon and send audio
  only to it. The host rebroadcasts each packet to everyone else with `FLAG_RELAYED` and relays peer
  presence (`PEER_JOINED` / `PEER_LEFT`), forming a star that also works when the hotspot isolates
  clients. Relayed packets are never relayed twice, and the jitter buffer drops duplicates by sequence.
- **Automatic fallback:** if the relay host disappears, clients keep any direct mesh sessions and
  switch back to direct sending; if a direct session drops while the host remains, relayed audio
  continues.
- **Pillion 1-to-1 fast path (default):** `SessionMode.PILLION` sets `TransportConfig.maxPeers = 1`.
  With only two nodes on a hotspot host↔client pair or a 1:1 LAN, audio is sent as direct unicast
  and relay fan-out/packet mutation is skipped; `WifiLanTransport.registerSession()` rejects extra
  peers. Switch to **Group Ride** (`SessionMode.GROUP`, `maxPeers = 0`) for 3+ rider mesh/relay.

Audio datagram header (big-endian):

```
0..1   'R' 'L'
2      version (1)
3      flags      bit0 START_OF_SPURT, bit1 RELAYED
4..19  sender UUID (MSB, LSB)
20..23 sequence number (frames sent in talk spurts)
24..27 sender monotonic timestamp (ms, wraps; diagnostics)
28..29 payload length in bytes
30..   PCM16 samples (big-endian)
```

### Jitter buffer

- Fixed 64-slot ring, sequence-sorted insertion, duplicate/late rejection, no allocation per push/pull.
- `START_OF_SPURT` resets playout; prefill adds 1 silence slot at default depth 2 (20 ms), depth 1..4.
- Loss of up to 4 frames: first miss fades the last frame by 6 dB, then silence; larger gaps resync.
- Underrun bursts raise target depth by one; 100 consecutive good frames lower it by one.
- After ~100 ms of empty pulls the spurt is declared finished; late tail packets are ignored.
- Built-in **target latency: 40 ms** default; adaptive range 20–80 ms (Group Ride).
- **Pillion profile (`JitterBuffer.pillion()`):** starts at **20 ms** (1 frame, no prefill delay),
  expands to **40 ms max** only after an underrun spurt, shrinks back after **40 consecutive good
  frames**, ends a talk spurt after **3 misses** (60 ms), and applies a **4 ms linear edge fade**
  on spurt end/underrun recovery instead of replaying the last frame.

### Bluetooth Classic (`BluetoothRfcommTransport`)

- Secure RFCOMM with app UUID `6f1d8a8e-5a3b-4c2e-9f1d-7b6a5c4d3e2f` (pair phones in system settings).
- Host: `listenUsingRfcommWithServiceRecord` + accept loop; Client: `createRfcommSocketToServiceRecord`
  with a 1.8 s auto-reconnect loop.
- Symmetric HELLO handshake, then multiplexed frames `[kind:1][length:2][payload]`:
  kind 1 = control message, kind 2 = audio datagram payload.
- Separate control/audio write queues; audio queue is capped at 6 frames (120 ms), dropping the
  oldest frame on stalls instead of accumulating latency.
- PING/PONG keepalive with a 9 s timeout; role switches and stop never emit false failure notices.
- Graceful degradation: missing permissions / disabled adapter produce non-fatal status messages and
  the reconnect/listen loop keeps retrying until stopped.

---

## 3. Audio engine

- **Capture:** `AudioRecord` with `MediaRecorder.AudioSource.VOICE_COMMUNICATION`, 16 kHz mono PCM16,
  20 ms reads. Hardware `AcousticEchoCanceler` (enabled only while the speaker route is active) and
  hardware `NoiseSuppressor` are attached to the record session; RNNoise runs in the DSP chain via
  JNI and falls back to the Kotlin chain when unavailable.
- **Transmit:** only frames with an active talk condition are sent: VOX gate open, PTT held, or
  latch on. The first frame of each transmission burst carries `FLAG_START_OF_SPURT`. In Pillion
  mode, bleed detection sees the remote-active state and can duck/close the local mic.
- **Sidetone:** optional `SidetoneMode.SUBTLE` mixes a −24 dB copy of the processed TX frame into
  playback for closed IEM/helmet users; automatically skipped on the speakerphone route.
- **Playback:** one output stream mixes all peer jitter buffers (integer mix bus, per-peer gain
  0–150% and mute), then the RX brickwall limiter, then `AudioTrack` with `USAGE_VOICE_COMMUNICATION`,
  `CONTENT_TYPE_SPEECH`, 2-frame buffer and `PERFORMANCE_MODE_LOW_LATENCY`.
- **Threads:** capture and playback run at `THREAD_PRIORITY_URGENT_AUDIO`.
- **Routing (`AudioRouteController`):**
  - API 31+: `availableCommunicationDevices` + `setCommunicationDevice`, priority:
    BLE headset (LE Audio) → Bluetooth SCO → wired headset/IEMs → USB headset/DAC → BLE speaker →
    speaker → earpiece. A "Force speakerphone" switch overrides to the built-in speaker.
  - API 26–30: `startBluetoothSco()` / `isSpeakerphoneOn` fallback.
  - `AudioDeviceCallback` re-evaluates on headset plug/unplug; `AudioFocusRequest` uses
    `USAGE_VOICE_COMMUNICATION`; capture suspends TX while focus is lost.
- **Measured/estimated latency budget:** capture frame 20 ms + network ~1–5 ms on LAN + jitter
  prefill 0–40 ms (Pillion fast path starts at 20 ms) + track buffer 20–40 ms ≈ **40–90 ms**
  typical in Pillion 1-to-1, higher in Group Ride with deeper jitter buffering. 16 kHz PCM was
  chosen over Opus to keep the payload dependency-free; Opus can be added behind the existing
  packet payload boundary.

---

## 4. Real-time voice DSP (`AudioProcessorChain`)

TX path: optional legacy NS hook → **2nd/4th-order HPF** → **RNNoise wet/dry** → **VAD hangover +
gate + bleed guard** → **compressor (BT SCO tighten)** → **presence EQ** → **horn tamer** →
**leveler** → **sidetone (TX copy)** → **brickwall limiter**.
RX path: mixed playback bus → **limiter** (soft-knee tanh + hard clamp at ceiling).

| Stage | Details |
|---|---|
| High-pass filter | 2nd-order (12 dB/oct) or 4th-order Butterworth (24 dB/oct), double-precision DF-II state, 60–240 Hz; Saigon Pillion 160 Hz / 4th order, Open Road 180 Hz / 4th order |
| Native RNNoise | Vendored xiph/rnnoise v0.2 via JNI/NDK (`libridelink_rnnoise.so`), 48 kHz / 480-sample chunks, 16/24/48 kHz streaming adapter (cubic-Hermite upsample + 13-tap FIR decimate), wet/dry 0–100 %, VAD telemetry; fails gracefully to dry/Kotlin chain with a clear log |
| VAD hangover | Strict 180–280 ms hold triggered by RNNoise VAD probability; single gate hold timer while RNNoise is active; gate `gateHoldMs` is the fallback without RNNoise |
| Noise gate / VAD | Per-sample 1 ms attack detector with 15 ms release, hysteresis, hold, attack/release gain ramp, −80 dB floor. `AUTO` for VOX, `FORCE_OPEN` for PTT/latch talk, `FORCE_CLOSED` when idle |
| Same-bike bleed guard | While partner RX is active and local raw mic is below `gateThreshold + priority margin` (default +6 dB), forces gate closed and ducks residual by −8 dB (−3..−12 dB, 12 ms attack / 140 ms release). Near-field voice or manual PTT/Latch overrides immediately |
| Hardware NS | `android.media.audiofx.NoiseSuppressor` attached to the AudioRecord session; toggle in DSP sheet; availability surfaced in live metrics |
| Compressor | Peak detector, threshold −60..0 dBFS, ratio 1..20, attack 0.5..100 ms, release 20..1000 ms, make-up 0..24 dB, gain-reduction telemetry; **BT SCO route** tightens by threshold −2.5 dB, ratio ×1.25, make-up +1.0 dB |
| Presence EQ | RBJ peaking biquad, default 2400 Hz / +3 dB / Q 0.9 |
| Horn / harshness tamer | Dynamic 2.5–4.5 kHz constant-peak band-pass attenuator (default 3400 Hz, up to −9 dB, soft knee), leaves low voice fundamentals untouched |
| Auto leveler | Slow gain matching toward −20 dBFS (boost up to +8 dB, cut up to −6 dB), relaxing to 0 dB when the gate is closed so idle noise is never lifted |
| Limiter (TX & RX) | Brickwall, default ceiling **−1.0 dBFS**, knee 2.5–3 dB; RX limiter sees the un-clamped mix sum in 32768 units |
| Sidetone | Off / Subtle (−24 dB processed TX copy), skipped on speaker route |

- **Zero allocation per frame** inside the chain and mixer loops.
- Non-finite samples are neutralised per stage (adapter, filters, gate, dynamics, limiter); double-precision
  filter state avoids low-frequency limit cycles.
- **Presets:** **Saigon Pillion** (default), **Open Road / Highway**, **BT SCO Helmet**, **Indoor / Test**;
  any slider change marks tuning as custom. Preset matching ignores the hardware NS, RX limiter and
  sidetone preference flags.
- Persisted in `SharedPreferences` (`PrefsStore`) and applied live. DSP profile version 2 migrates a
  v1 install once to Saigon Pillion while preserving hardware NS, RX limiter and sidetone toggles.

---

## 5. Intercom UX

- **Session modes:** **Pillion 1-to-1** (default, one partner, hands-free VOX, direct unicast fast
  path) and **Group Ride** (3+ riders, mesh/relay). Selectable on the main screen and persisted.
- **Talk modes:** Open Mic (VOX, default for Pillion), Push-to-Talk (hold), Latch (tap toggle).
- **PTT / mute triggers:**
  - 178 dp on-screen dial (PRESS & HOLD in PTT, tap in Latch) with haptic feedback.
  - Hardware **Volume Up/Down** while the app is on screen (PTT hold or Latch toggle; VOX leaves
    volume keys to the system).
  - Paired headset **media button** (`HEADSETHOOK`, `MEDIA_PLAY_PAUSE`, `MEDIA_PLAY`, `MEDIA_PAUSE`)
    through an active platform `MediaSession` in the foreground service — works with screen off.
  - **Pillion media tap:** with "Pillion headset tap toggles mute" on (default), one headset tap
    toggles Mute/Unmute regardless of talk mode; key-up is consumed. Turning it off restores
    talk-mode media-key behavior.
- **Main screen:** session mode selector, hero **Mute/Unmute** button (60 dp glove-friendly) and
  **End Session**, live TX/RX dB meters, gate/compressor/limiter/routing chips, big talk dial,
  partner card, per-peer mute/0–150 % volume, Bluetooth host/connect panel, and a diagnostics panel
  showing mode (`Pillion 1-to-1`/`Group`), route (`hotspot`/`wifi_lan`/`bt_sco`), RNNoise state
  (`active`/`fallback`), VAD score, jitter target and underruns.
- **DSP sheet:** 2×2 presets, RNNoise enable/strength/VAD threshold/hangover, HPF cutoff and
  2nd/4th-order toggle, bleed guard and duck/margin, gate/compressor/BT SCO tighten,
  presence EQ, horn tamer, leveler, sidetone, limiter ceiling, hardware NS, Pillion media tap,
  force speakerphone, audio cues, rider name.
- **Audio cues:** quiet ToneGenerator beeps on rider connect/disconnect and PTT key-down/key-up
  (throttled so hub teardown does not produce a beep storm).
- **Bluetooth permissions:** `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE` (API 31+)
  with legacy `BLUETOOTH`/`BLUETOOTH_ADMIN` capped at API 30; `NEARBY_WIFI_DEVICES` (API 33+),
  `ACCESS_LOCAL_NETWORK` (Android 17 / API 37+ — a dangerous runtime permission that gates LAN
  sockets and broadcast beacons; without it discovery silently finds zero riders), and
  `POST_NOTIFICATIONS` requested from the onboarding screen; optional permissions can be skipped and
  granted later in system settings. If Android stops showing a prompt after denial, the onboarding
  primary button switches to **Open app settings**.

---

## 6. Build, test, run

Requirements: JDK 17+ (built with JDK 21), Android SDK platform 36, build-tools 35+.
`local.properties` points at the local SDK (`sdk.dir=/DATA/Android/Sdk` here).

Native build: NDK `27.0.12077973`, CMake `3.22.1`. The RNNoise library is built for
`arm64-v8a` and `armeabi-v7a` only (NEON enabled on 32-bit ARM); x86/x86_64 emulator builds fall
back to the Kotlin DSP chain.

```bash
./gradlew assembleDebug        # debug APK
./gradlew testDebugUnitTest   # 65 JVM unit tests
./gradlew lintDebug           # Android lint (0 errors)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Verified in this workspace (v1.1):

- `./gradlew assembleDebug testDebugUnitTest lintDebug` — **BUILD SUCCESSFUL**, APK ~28 MB at
  `app/build/outputs/apk/debug/app-debug.apk`
- **65 JVM unit tests, 0 failures** — `DspChainTest` 11, `PillionDspTest` 13, `RnnoiseAdapterTest` 12,
  `JitterBufferTest` 13, `PillionJitterBufferTest` 5, `WireProtocolTest` 11
- **Lint: 0 errors, 24 warnings** (dependency-update suggestions, `UseKtx` in `PrefsStore`, manifest
  minSdk attribute notices, and the expected `ChromeOsAbiSupport` notice for ARM-only native ABIs)
- **Native ABI in APK:** `lib/arm64-v8a/libridelink_rnnoise.so` (~5.9 MB, ELF64 AArch64) and
  `lib/armeabi-v7a/libridelink_rnnoise.so` (~5.7 MB, ELF32 ARM, `Tag_Advanced_SIMD_arch: NEONv1`);
  all four JNI exports present (`nativeCreate`, `nativeDestroy`, `nativeReset`, `nativeProcess`)

Real-device checks (3 USB phones on one Wi-Fi LAN, plus Bluetooth headsets):

- **Wi-Fi LAN mesh (3 phones):** each phone discovers the other two directly; full-duplex audio
  verified from every phone to both peers (20 ms jitter target, TX gate/compressor telemetry live).
- **Relay host (3 phones):** one phone in **Hotspot Host**, two clients in **Wi-Fi LAN**; host fan-out
  verified client→host, client→other client, and host→both clients, including over a real Android
  soft AP (phone hotspot bridged on 2.4 GHz).
- **Bluetooth RFCOMM:** phone-to-phone host/client in both role directions, auto-reconnect after
  toggling Bluetooth, media-key PTT with the screen off.
- **Headset routing:** classic Bluetooth helmet headsets on two phones became the active
  communication device (`bt_sco`, SCO active) and carried two-way intercom audio; media-key/Latch and
  on-screen push-to-talk both worked while routed to the headsets.
- **Android 17 local network permission:** launching with `ACCESS_LOCAL_NETWORK` revoked triggers the
  runtime request; once granted, the third phone discovers and joins the group automatically.

### Quick ride test

1. Install RideLink on two or more phones on the same Wi-Fi router.
2. Grant Microphone (required); grant Nearby Wi-Fi / Nearby devices / Notifications for discovery and
   Bluetooth. On Android 17+ also allow **Local Network** access when requested, otherwise the LAN
   beacons and audio sockets are blocked and no riders are found.
3. **Pillion 1-to-1 (default):** keep **Pillion 1-to-1** on both phones. Phone A: Wi-Fi LAN or
   Hotspot Host → **Start Intercom**; phone B: join the same LAN/hotspot (or A's hotspot) and start
   Wi-Fi LAN. One partner connects; Open Mic (VOX) is selected by default.
4. Group Ride: switch both/all phones to **Group Ride** before starting (or restart the session);
   one phone may run **Hotspot Host** and relay the others in **Wi-Fi LAN**.
5. Bluetooth fallback: pair the phones in Android Bluetooth settings. One phone starts a Bluetooth
   session (host/listening); on the other, tap **Connect** next to the paired phone in the Bluetooth
   panel (or both wait and let the other initiate after switching roles).
6. For screen-off headset control, connect a Bluetooth helmet headset: in Pillion mode a single
   media tap toggles Mute/Unmute; in PTT/Latch (or with Pillion tap toggle off) the media key
   follows the talk mode.

### Two-rider same-bike checklist (Pillion 1-to-1)

Run with two phones and one helmet headset each, audio split between driver and pillion:

1. **Wind-facing driver headset:** at 40–50 km/h the driver's open-mic wind/exhaust roar is strongly
   reduced by the 160 Hz 24 dB/oct HPF + RNNoise; pillion hears speech, not buffeting.
2. **Pillion behind:** the pillion's voice (more shielded) remains clear and is level-matched to the
   driver; verify the leveler does not pump or lift idle hiss between sentences.
3. **Stop-and-go traffic:** idle engine/exhaust at red lights stays gated; first syllables after
   silence are not clipped (VAD hangover 220 ms) and the gate closes cleanly between sentences.
4. **Horn blasts:** a car/motorbike horn near the mic is noticeably tamed (2.5–4.5 kHz tamer) without
   making speech muffled.
5. **Direct voice vs intercom echo:** while one rider talks, the other's mic stays quiet (bleed guard
   closed/ducked) — no delayed echo of the partner's voice; interrupt by speaking loudly or holding
   PTT to confirm the near-field/manual override works.
6. **`HEADSETHOOK` toggle:** with screen off, one tap on the headset media button toggles
   Mute/Unmute in Pillion 1-to-1; the on-screen hero button and diagnostics reflect the same state.
7. **Diagnostics:** confirm mode = `Pillion 1-to-1`, route = `hotspot`/`wifi_lan`/`bt_sco`,
   RNNoise = `active` (or `fallback` on an emulator/non-ARM device), jitter target 20–40 ms and
   underruns staying near zero.

### Known limitations / next steps

- Native RNNoise v0.2 (JNI/NDK) is now vendored for `arm64-v8a` and `armeabi-v7a`; no native
  Opus/Oboe yet, so the transport still uses PCM16 over UDP/RFCOMM with AudioRecord/AudioTrack.
  Non-ARM ABIs (x86/x86_64 emulators) run the Kotlin DSP fallback. The packet payload boundary
  remains the intended extension point for Opus.
- Multi-device flows were exercised on three physical phones, but quantitative end-to-end latency,
  AEC quality, RFCOMM throughput and behavior across arbitrary APs/OEM ROMs have not been benchmarked.
  Broadcast filtering on some APs and OEM NSD quirks remain environmental risks; UDP beacons with
  unicast replies are the primary discovery path.
- On Android 17+ the `ACCESS_LOCAL_NETWORK` runtime permission is mandatory for LAN discovery and
  audio; if it is revoked in system settings the session starts but sees no riders until re-granted.
- Hotspot Host mode assumes one relay host per group; NSD discovery is disabled there because UDP
  beacons with unicast replies are more reliable on Android hotspots.
- Media-key PTT support depends on the headset sending standard media button events; some headsets
  only control their own proprietary protocol.
- This is an offline intercom: audio and control packets are not encrypted. Use it only on trusted
  local networks/hotspots.
