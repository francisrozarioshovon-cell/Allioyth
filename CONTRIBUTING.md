# Contributing to Allioyth

Thank you for your interest in contributing to **Allioyth**!

## Guiding Principles

1. **Privacy & Transparency First:** Never add third-party analytics, tracking SDKs, hidden telemetry, or external relay servers.
2. **Banking-App Clean:** Avoid requiring Root, Shizuku, Magisk, or Android Accessibility Services. Stick to standard, documented Android APIs.
3. **Zero Secrets in Git:** Never commit `.jks` keystores, signing passwords, Telegram Bot Tokens, personal Chat IDs, phone numbers, or API keys.
4. **Educational & Ethical Scope Only:** Contributions that add covert surveillance, stealth hiding, or permission bypass mechanisms will not be accepted.

## Local Development Setup

1. Clone the repository and open it in **Android Studio (Ladybug+)** or build from CLI with **JDK 17** and **Android SDK 35** (`compileSdk = 35`, `minSdk = 28`).
2. Create a local `local.properties` file (already git-ignored):
   ```properties
   sdk.dir=/path/to/your/android-sdk
   ```
3. Run the unit test suite before and after every change:
   ```bash
   gradle testDebugUnitTest --no-daemon
   ```
4. Build a debug APK to test on a physical Android 9–16 device:
   ```bash
   gradle assembleDebug --no-daemon
   ```

## Pull Request Checklist

- [ ] All unit tests pass (`gradle testDebugUnitTest`) and new logic includes JUnit coverage in [`AllioythEngineTest.kt`](app/src/test/java/com/allioyth/forward/AllioythEngineTest.kt).
- [ ] No hardcoded tokens, personal Chat IDs, phone numbers, or signing credentials anywhere in the diff.
- [ ] New permissions (if any) are strictly justified, runtime-optional, and documented in `README.md`.
- [ ] Changes preserve backward compatibility with Android 9 (API 28) through Android 16.
