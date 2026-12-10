# WiFiBridge Hotspot (Samsung Galaxy M11 Ready)

Standalone Android (Kotlin) app for sharing an active Wi-Fi connection over **Wi-Fi Direct + Local HTTP/HTTPS Proxy**—specifically verified for **Samsung Galaxy M11** (Android 10 / 11 / 12, One UI Core, 2.4 GHz Wi-Fi b/g/n) as well as newer Samsung devices (Android 13–15).

## Samsung Galaxy M11 Compatibility Fixes Included
- **2.4 GHz Wi-Fi Direct band**: Galaxy M11 uses a 2.4 GHz Wi-Fi chip (`802.11 b/g/n`). The app explicitly requests 2.4 GHz for Wi-Fi Direct and automatically falls back to the standard system `createGroup()` API if One UI rejects custom group parameters.
- **Location (GPS) check for Android 10–12**: Android 10–12 requires Location to be switched ON for Wi-Fi Direct group creation; the app checks this automatically and prompts you if it is off.
- **Wi-Fi Low-Latency Lock + WakeLock**: Prevents Samsung One UI Core from putting the Wi-Fi radio to sleep while the screen is off.

## Option 1: Build APK on PC (Android Studio)
1. Unzip `WiFiBridgeHotspot-SamsungM11-Final.zip`.
2. Open **Android Studio** > **Open** > select the `WiFiBridgeHotspot` folder.
3. Wait for Gradle Sync to finish.
4. Go to **Build > Build Bundle(s) / APK(s) > Build APK(s)** (or plug in your Samsung M11 with USB Debugging enabled and click **Run ▶**).
5. Copy `app/build/outputs/apk/debug/app-debug.apk` to your Samsung M11 and install it.

## Option 2: Build APK Online Without a PC (GitHub Actions)
1. Create a free GitHub repository and upload the contents of the `WiFiBridgeHotspot` folder.
2. Open the **Actions** tab > **Build Debug APK** > click **Run workflow**.
3. Once finished (2–3 minutes), download the `WiFiBridge-debug-apk` artifact and install the `.apk` on your Samsung M11.

## How to Use on Samsung Galaxy M11
1. Connect your Samsung M11 to Wi-Fi and make sure **Location (GPS)** is turned ON.
2. Open **WiFiBridge** and tap **Start Wi-Fi Bridge** (allow Location / Nearby Devices permission).
3. On the **other phone or laptop**:
   - Connect to the `DIRECT-...` Wi-Fi network name and password shown in the app.
   - Open that Wi-Fi network's **Advanced / Proxy** settings:
     - **Proxy**: `Manual`
     - **Proxy hostname**: `192.168.49.1` (or the exact IP shown in the app)
     - **Proxy port**: `8282`
   - Save and reconnect.

## Recommended Samsung M11 Setting
- Go to **Settings > Apps > WiFiBridge > Battery** and set it to **Unrestricted** so One UI doesn't stop the bridge in the background.
