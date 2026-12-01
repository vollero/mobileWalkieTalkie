# Outing Radio

Hands-free group radio for runners and cyclists. Up to ten riders join a private outing with an eight-character code. While listening, speech near the headset microphone can go out to everyone in the group. Mute silences your outgoing audio and keeps incoming speech playing. Ending the outing as host disconnects everyone.

## Try it on two phones

You need Android 12 or later, a Bluetooth calling headset for each phone, and automatic date and time on both phones and the relay. The pilot uses frame timestamps to discard late audio. For the USB test use a computer with Docker, Android platform tools, JDK 17, Android SDK Platform 36 and Build Tools 35.0.0.

1. From the repository root, build and run the relay in one terminal.

   ```sh
   docker build -t outing-radio-relay ./relay
   docker run --rm -p 127.0.0.1:8080:8080 outing-radio-relay
   ```

2. In another terminal, build the debug APK.

   ```sh
   ./gradlew :app:testDebugUnitTest :app:assembleDebug
   adb devices
   ```

3. Enable USB debugging, connect both phones, and repeat these commands for each serial number from `adb devices`.

   ```sh
   adb -s SERIAL reverse tcp:8080 tcp:8080
   adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
   ```

4. Connect each headset and open Outing Radio. Enter `http://127.0.0.1:8080` on both phones. **Create outing** on one and **Join with code** on the other. The code appears at the top of the host's screen.
5. On each phone, tap **Start listening** and grant microphone and Nearby devices access. Allow notifications for lock-screen controls. When both screens show **2 online**, lock them, speak on one headset, and listen on the other. Separate the headsets enough to avoid acoustic feedback.

## Outdoor pilot

Run the same container on your host and put an HTTPS reverse proxy in front of its loopback port. For example, with Caddy on the host, a domain pointing to it, and ports 80 and 443 reachable, use the following Caddyfile with your domain. Caddy handles the WebSocket upgrade. Enter the HTTPS origin on both phones. The USB loopback exception is debug-only.

```caddyfile
radio.example.org {
    reverse_proxy 127.0.0.1:8080
}
```

The relay keeps memberships and audio in RAM. A restart ends all outings. A room expires after six hours. Disconnected members have fifteen minutes to rejoin with their existing session, including the host. A disconnected host leaving while offline may keep the outing alive until expiry. The server limits room creation and join attempts to 40 per minute per connecting IP. Riders behind a single reverse proxy share this quota. Use one relay instance per pilot.

The two network hops use TLS in this configuration, and the trusted relay can read the audio. The app persists only the last successful relay origin. Membership credentials stay in process memory. A killed app must rejoin. Keep audio and authorization headers out of any added infrastructure logs.

## Implementation and tests

The Kotlin client starts its foreground microphone service from the visible app. It selects a Bluetooth communication device, captures 16 kHz mono PCM in 20 ms frames, and uses an adaptive energy threshold to detect speech. The 300 ms rolling buffer preserves the opening sound during channel requests. The relay grants one rider the floor, then forwards their live frames. A busy tone signals a lost claim. A 700 ms pause, mute, disconnect or a 30-second limit releases the floor. Frames more than a second old are discarded. PCM uses about 256 kbit/s per active audio stream before transport overhead.

With Go 1.22 or later, run the relay tests from `relay` with `go test -race ./...`. They exercise simultaneous claims, frame freshness, room limits, membership expiry, and real WebSocket clients on an in-memory connection. Android JVM tests cover onset buffering, busy suppression, release, grant timeout, and discarding disconnected audio. GitHub Actions is configured to run both suites and attach the Gradle-built debug APK.

## Field acceptance

| Try | Check |
| --- | --- |
| Lock both phones, say a short sentence | The listener hears the first word while the speaker is still talking. Measure onset-to-playback delay against the one-second target. |
| Add a third phone, start two speakers together | The listener hears a single rider. The other speaker hears one busy tone and can try again after a pause. |
| Mute mid-sentence, then reverse roles | The other rider stops hearing you. You can still hear their reply. |
| Disconnect the headset or take a call | Capture and playback pause. Listen for any leak to the handset speaker. Reconnect and explicitly start listening again. |
| Lose coverage for five minutes and return | The app reconnects and plays fresh speech. There is no catch-up playback. |
| Ride or run for thirty minutes | Record headset and phone models, false activations during wind or breathing, clipped words, latency, data use, and battery drain. |
| Leave, then have the host end the outing | Microphone access ends locally. The host ending the outing closes every connection and invalidates the code. |

Before a Play test release, complete the physical-device pilot, select the production codec using field measurements, prepare a privacy policy and Play Console disclosures for microphone use and group audio, and build a release-signed Android App Bundle. Keep production signing keys outside the repository.

Licensed under Apache 2.0. See [LICENSE](LICENSE).
