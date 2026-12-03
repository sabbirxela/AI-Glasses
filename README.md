# AI Glasses app (phone brain)

Receives photo + voice from the ESP32-S3 glasses over the phone hotspot and answers out loud.

* Online: Gemini (needs your API key typed in the app, and internet on the phone).
* Offline: on-device ML Kit reads text and names objects (no internet, no key). Tick "Offline mode" to test it.

Build: push this folder to GitHub. The "Build debug APK" workflow makes `app-debug.apk` under Actions > Artifacts.
Use: turn the phone hotspot ON, open the app, tap START, type the IP it shows into the glasses setup page.
