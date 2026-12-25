# Security Policy

## Security Architecture

Allioyth is designed with a **strictly personal, direct-to-Telegram architecture**:

- **Zero Intermediary Servers:** All notifications, media, and bot commands flow directly between your own Android device and Telegram's official HTTPS Bot API (`api.telegram.org`) using a bot token that only you own.
- **Encrypted Local Secrets:** Bot tokens, chat IDs, and optional AI API keys are stored using AndroidX `EncryptedSharedPreferences` (`AES256-GCM` / `AES256-SIV` backed by Android Keystore).
- **PIN & Biometric Vault:** Access to the app UI is protected by a salted `PBKDF2WithHmacSHA256` PIN hash with configurable auto-lock and optional Android Biometric authentication.
- **Encrypted Config Backups:** `.allioyth` backup exports use `PBKDF2WithHmacSHA256` + `AES-256-GCM` with a user-supplied passphrase.
- **Verified OTA Updates:** Downloaded APK updates are validated against their manifest `SHA-256` digest before being passed to Android's package installer, and Android enforces matching APK signing certificates on upgrades.
- **Minimal Attack Surface:** Allioyth requires **no root**, **no Shizuku**, and **no Accessibility Service**.

## Supported Versions

| Version | Supported |
| --- | --- |
| `1.4.x` | Yes |
| `< 1.4.0` | No (please upgrade to `1.4.2+`) |

## Reporting a Vulnerability

If you discover a security vulnerability in Allioyth:

1. **Do not** open a public GitHub Issue containing exploit details or sensitive traces.
2. Use GitHub's **Security Advisories** ("Report a vulnerability") tab on this repository, or open a minimal contact issue requesting a private channel.
3. Include affected version, Android OS version, reproduction steps, and potential impact.

## Responsible Use Reminder

Allioyth is strictly intended for **educational study and personal use on devices you personally own and control**. Installing or operating notification/telemetry software on another person's device without their explicit, informed consent is unethical and illegal in most jurisdictions.
