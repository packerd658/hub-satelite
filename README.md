# Hub Satellite

A Nest Hub-style Home Assistant voice satellite for an old Android phone (built for a Galaxy S10e).

- **On-device wake word** (openWakeWord: Hey Jarvis, Alexa, Hey Mycroft, Hey Rhasspy). Audio only goes to HA after the wake word.
- **Assist pipeline** over the HA websocket: your STT, conversation agent (Ollama works) and Piper TTS.
- **Nest Hub-style screen**: big clock, date, and weather over a photo frame (Immich album) or a slow gradient. When you talk, a panel slides up showing what you said and HA's reply, streaming text from LLM agents as it arrives.
- Follow-up questions work when the agent asks one (continue conversation).

## Build
Push this folder to a GitHub repo. The **Build APK** action runs and uploads `HubSatellite-apk` (Actions tab → latest run → Artifacts).
Or open it in Android Studio and run it. The wake word models download automatically on the first build.

## Set up on the phone
1. Install the APK and allow the microphone.
2. Fill in the HA URL and a long-lived token (HA → your profile → Security → Long-lived access tokens).
3. Optional: Assist pipeline ID, weather entity, and Immich URL, API key and album ID for photos.
4. Say the wake word, or tap the screen to talk. Tap again to stop. Long-press for settings.

## Kiosk tips
- Pressing Home asks which home app to use. Choose Hub Satellite → Always so it starts on boot.
- Settings → Battery → More battery settings → turn on **Protect battery** (85% limit) since it'll stay plugged in.
- Turn off battery optimization for Hub Satellite so Android doesn't put it to sleep.
