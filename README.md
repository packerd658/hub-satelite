# Hub Satellite

A Nest Hub-style Home Assistant voice satellite for an old Android phone (built for a Galaxy S10e, Android 12, arm64).

- **On-device wake word** (openWakeWord: Hey Jarvis, Alexa, Hey Mycroft, Hey Rhasspy). Audio only goes to HA after the wake word.
- **Assist pipelines**: your STT, conversation agent (Ollama works) and Piper TTS, with follow-up questions (continue conversation).
- **Two voice modes**:
  - **Direct**: the hub runs Assist over the HA websocket.
  - **ESPHome satellite**: HA adds the hub as an ESPHome device (an `assist_satellite`), so automations can make it speak (**Announce**) or ask you something (**Start conversation**), and the pipeline and wake word can be picked from HA.
- **Nest Hub-style screen**: big clock, date, and weather with today's high and low, over one of these backgrounds:
  - an Immich photo album (crossfades every 30 s)
  - animated **Froggy weather** scenes from [froggy-weather-card](https://github.com/drcursor/froggy-weather-card), matched to the weather and time of day
  - a slow gradient

  When you talk, a panel slides up showing what you said and HA's reply.

## Install / update
Download the APK from the [latest release](https://github.com/packerd658/hub-satelite/releases/tag/latest), or install it from a computer with the phone on USB debugging:

```bash
wget -O HubSatellite.apk https://github.com/packerd658/hub-satelite/releases/download/latest/HubSatellite.apk
adb install -r HubSatellite.apk
```

`-r` updates in place and keeps your settings. If adb says **signatures do not match**, the installed copy was signed with a different key, for example a build from before the signing key was set up. Uninstall once (`adb uninstall com.layeredmidwest.hubsatellite`), install again and re-enter your settings.

**Tip:** [scrcpy](https://github.com/Genymobile/scrcpy) shows the phone on your computer, so you can paste the long token and keys with Ctrl+V. If a field ignores the paste, use Left Alt+Shift+V.

## Set up on the phone
1. Install the APK and allow the microphone.
2. Long-press the screen to open settings. Enter the **HA URL** and a **long-lived token**. A bare IP works and becomes `http://<ip>:8123`. To create the token, go to HA → your profile → Security → Long-lived access tokens.
3. Optional: weather entity, Assist pipeline ID (Direct mode), background, and Immich settings.
4. Say the wake word, or tap the screen to talk. Tap again to stop. Long-press for settings.

If something isn't working, the pill in the **top-right corner** says why. For example: token rejected, can't reach HA, an Immich error, or "Add in HA → ESPHome …".

### ESPHome satellite mode (announcements)
1. Settings → **Voice** → **ESPHome satellite** → Save. The status pill shows the phone's IP.
2. In HA, the hub may show up under **Settings → Devices & services → Discovered**. If not, use **Add integration → ESPHome**, enter the phone's IP and port **6053**, and leave the encryption key empty.
3. On the hub's device page, choose the Assist pipeline and wake word.
4. In automations, use **Assist satellite: Announce** or **Assist satellite: Start conversation** on the hub.

HA connects *to the phone*, so HA has to be able to reach it. If they're on different networks, run Tailscale on the phone and add the hub by its `100.x` address. The connection is plaintext (no API encryption key).

### Immich photos
- **Immich URL**: the full address with the port, e.g. `http://192.168.1.20:2283`.
- **API key**: Immich → profile picture → Account Settings → API Keys. It needs at least `album.read`, `asset.read` and `asset.view`.
- **Album ID**: the code after `/albums/` in the album's address in the Immich web page.

### Froggy weather background
1. In HA, install **froggy-weather-card** through HACS: Custom repositories → `https://github.com/drcursor/froggy-weather-card` → type Dashboard.
2. Check that HA serves it: `http://<ha>:8123/hacsfiles/froggy-weather-card/fields_day_sunny_landscape.webm` should play.
3. Hub settings → **Background** → **Froggy weather**, then pick a scene (Fields, Hill, Mushroom or Random). For a manual install, set the path to `/local/froggy-weather-card`.

The scene follows your weather entity and `sun.sun`. The frog artwork is Google's (via the card). It isn't included in this app. The hub streams it from your own HA.

## Kiosk tips
- Pressing Home asks which home app to use. Choose Hub Satellite → Always so it starts on boot.
- Settings → Battery → More battery settings → turn on **Protect battery** (85% limit), since it stays plugged in.
- Turn off battery optimization for Hub Satellite so Android doesn't put it to sleep.
- Android 12 shows a green mic icon while the wake word listens. That's a system privacy indicator, so the app can't hide it.

## Build
GitHub Actions (`.github/workflows/build.yml`) builds a release APK on every push. Every run uploads the `HubSatellite-apk` artifact, and pushes to `main` also update the `latest` release. Or open the project in Android Studio. The wake word models are downloaded on the first build.

The APK only includes `arm64-v8a`. Builds are signed with a fixed key from two repository secrets, so updates install over each other:

| Secret | Value |
|---|---|
| `SIGNING_KEYSTORE_B64` | `base64 -w0` of a PKCS12 keystore with key alias `hub` |
| `SIGNING_PASSWORD` | the keystore password, which is also the key password |

Create the keystore with:

```bash
keytool -genkeypair -keystore hub-release.jks -storetype PKCS12 -alias hub -keyalg RSA -keysize 2048 -validity 36500 -dname "CN=Hub Satellite"
```

Keep a backup of the keystore. Without the secrets, CI falls back to a throwaway debug key, and that APK won't update over an existing install.
