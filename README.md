# DriveNote Auto

An Android & Android Auto voice note app that lets drivers capture quick notes hands-free and email them directly to themselves with the captured text as the subject line.

## Features

- **Android Auto Car Screen (`androidx.car.app.category.MESSAGING`, Car API Level 7+):**
  - WhatsApp-style **`DriveNote: Note to Self`** `ConversationItem` directly on the main car screen for inline Assistant playback and **Reply** voice capture.
  - **Dictate Voice Note** hands-free speech capture with a cancelable auto-send countdown.
  - **Type Note** on-screen keyboard entry (`SearchTemplate`).
  - **History** screen in the `ActionStrip` showing sent/failed/saved statuses with **Clear List**.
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

> Note: Because `DriveNoteCarAppService` declares `androidx.car.app.category.MESSAGING` (`minCarApiLevel = 7`), install via Android Studio / ADB (with Android Auto Developer Unknown Sources enabled) or Google Play Internal / Closed Testing.

## Testing with Desktop Head Unit (DHU)

1. On your Android phone, open **Settings → Apps → Android Auto** (or **Connected Devices → Android Auto**).
2. Tap **Version** 10 times to enable **Developer Settings**.
3. Open **⋮ → Start head unit server**.
4. Connect your phone over USB and run `desktop-head-unit`.
