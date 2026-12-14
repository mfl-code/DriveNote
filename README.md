# DriveNote Auto

An Android & Android Auto voice note app that lets drivers capture quick notes hands-free and email them directly to themselves with the captured text as the subject line.

## Features

- **Android Auto Car Screen (`androidx.car.app.category.MESSAGING`, Car API Level 7+):**
  - WhatsApp-style **`DriveNote: Note to Self`** `ConversationItem` directly on the main car screen for inline Assistant playback and **Reply** voice capture.
  - **Dictate Voice Note** hands-free speech capture with a cancelable auto-send countdown.
  - **Type Note** on-screen keyboard entry (`SearchTemplate`).
  - **History** screen in the `ActionStrip` showing sent/failed/saved statuses with **Clear List**.
  - **Utilities** screen (wrench icon button next to **History** in the `ActionStrip`):
    - **Turn Phone GPS On:** One-way GPS enable silently via **Shizuku** / `WRITE_SECURE_SETTINGS` (or falls back to opening the phone's Location Settings).
    - **Email My Location:** Captures a fresh GPS fix (with street address when available and a Google Maps link) and emails it to yourself.
- **Audio Confirmation:** Navigation-focused (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`) chime over car speakers via `AudioTrack`.
- **Android Auto Notification Support:** Silent `NotificationCompat.MessagingStyle` background prompt with `RemoteInput` voice reply.
- **Email Delivery Options:**
  - **SMTP:** Silent background delivery via Gmail SMTP (16-character App Password with built-in test).
  - **`mailto:`:** Opens your phone's default mail app pre-filled.
  - **None (Local Only):** Saves notes in history with chime confirmation without sending email.

## Building in Android Studio

1. Open **Android Studio** and choose **Open**, then select this repository's root folder.
2. Wait for Gradle sync to finish.
3. Build a debug APK via **Build → Build Bundle(s) / APK(s) → Build APK(s)** (output at `app/build/outputs/apk/debug/app-debug.apk`), or run:
   ```bash
   ./gradlew assembleDebug
   ```
4. To publish an update to **Google Play Internal / Closed Testing**: increment `versionCode` in `app/build.gradle.kts`, then use **Build → Generate Signed App Bundle / APK**.

## Installing on Your Phone (via UnknownAuto & Shizuku)

Android Auto ignores sideloaded Car App Library (`MESSAGING`) apps unless Android records them as installed from the Google Play Store. To install a self-built APK and have it appear on your car screen without Play Store distribution, use **Shizuku** + **UnknownAuto**:

### 1. Get & Start Shizuku
1. Install **Shizuku** from the Google Play Store or from its official GitHub releases:
   - Play Store / GitHub: https://github.com/RikkaApps/Shizuku/releases
2. On your phone, enable **Developer options** (**Settings → About phone → tap Build number 7 times**).
3. Go to **Settings → System → Developer options** and enable **Wireless debugging**.
4. Open **Shizuku**, tap **Pairing**, then tap **Developer options → Wireless debugging → Pair device with pairing code** and enter the 6-digit code in the Shizuku notification.
5. Return to **Shizuku** and tap **Start** (keep Wireless debugging enabled while starting).

### 2. Get UnknownAuto
1. Download the latest `UnknownAuto` APK from GitHub Releases:
   - https://github.com/GitMag/UnknownAuto/releases
2. Install the **UnknownAuto** APK on your phone.

### 3. Install DriveNote Auto with UnknownAuto
1. Open **UnknownAuto** and grant **Shizuku** access when prompted.
2. Select the built DriveNote Auto APK (`app/build/outputs/apk/debug/app-debug.apk`).
3. Tap **Install** and confirm the system installer prompt. UnknownAuto routes the install through Shizuku with the Play Store installer flag so Android Auto recognizes DriveNote Auto on your car screen.

> **Alternative:** You can also distribute signed `.aab` builds via **Google Play Internal Testing** (note that `MESSAGING` apps cannot be promoted to Play Store Production without Google messaging-partner approval).

## Testing with Desktop Head Unit (DHU)

1. On your Android phone, open **Settings → Apps → Android Auto** (or **Connected Devices → Android Auto**).
2. Tap **Version** 10 times to enable **Developer Settings**.
3. Open **⋮ → Start head unit server**.
4. Connect your phone over USB and run `desktop-head-unit`.
