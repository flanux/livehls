# livehls

Streams the phone screen (plus microphone and/or internal audio) as a **live HLS** link.
Open the link in mpv, VLC or ffplay on any device on the same network.

    screen -> H.264 encoder ----+
    mic + internal audio -> AAC +-> MPEG-TS muxer -> 2 s segments + live.m3u8 -> HTTP server (port 8080)

## Build with GitHub Actions (no local build needed)

Push to `main`: the workflow in `.github/workflows/build.yml` builds the APK on GitHub's runner and
attaches it to the run as an artifact. Push a tag like `v1.0` and it also publishes a GitHub Release
with `livehls.apk`, which you can download straight on the phone.

## Build and install locally

    cd livehls
    ./gradlew assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk
    adb shell am start -n com.charls.livehls/.MainActivity
    adb logcat -s LiveHls            # in another terminal

Needs: JDK 17, ANDROID_HOME pointing at an SDK with platforms;android-36 (same as ~/recorder).
First build downloads AGP 9.0.1 and uses Gradle 9.1.0 (same versions as your working apps).

## Use

1. Tick Microphone and/or Internal audio, tap **Start streaming**, allow the permissions and "Start now".
2. The app shows the link, e.g. `http://192.168.1.20:8080/3fa9c1b2d4/live.m3u8`.
   The random part is a token that changes every start, so only people you give the link can watch.
3. On another device on the same Wi-Fi (or connected to the phone's hotspot):

       mpv  <link>
       vlc  <link>
       ffplay <link>

   The first request waits until the first segments exist (about 4-6 seconds).
4. **Stop** in the app, or tap the notification to come back.

## Things to know

- Latency is about 6-10 seconds. That is how HLS works.
- Video is scaled so the short side is 720 px, 4 Mbps; audio is AAC 128 kbps, 44.1 kHz stereo.
- Start the stream in the orientation you want; rotating the phone afterwards stretches the picture.
- Internal audio only captures apps that allow it (most media apps do; some DRM or call apps do not).
- Segments live in the app cache and only the last few are kept. Nothing is saved to the gallery.
- On Xiaomi/MIUI set Battery saver to "No restrictions" for this app or the stream may be killed.

## Release signing (optional)

Create a keystore once and keep it outside the project:

    keytool -genkeypair -v -keystore ~/keys/livehls-release.jks -alias livehls -keyalg RSA -keysize 2048 -validity 10000

Put this in ~/.gradle/gradle.properties:

    RELEASE_STORE_FILE=/home/rootd/keys/livehls-release.jks
    RELEASE_STORE_PASSWORD=...
    RELEASE_KEY_ALIAS=livehls
    RELEASE_KEY_PASSWORD=...

Then `./gradlew assembleRelease` and check with
`~/Android/Sdk/build-tools/36.0.0/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk`.
Without those properties the release build is simply unsigned.
