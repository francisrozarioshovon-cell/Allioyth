package com.allioyth.forward.security

import com.allioyth.forward.data.ConfigStore
import java.security.MessageDigest
import java.security.SecureRandom

object PinCrypto {
    fun generateSalt(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashPin(pin: String, salt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        var digest = "$salt:$pin".toByteArray(Charsets.UTF_8)
        repeat(5000) {
            digest = md.digest(digest)
        }
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}

class PinManager(private val config: ConfigStore) {

    @Volatile
    var isUnlocked: Boolean = false
        private set

    fun isPinEnabled(): Boolean = config.pinEnabled && config.pinHash.isNotEmpty()

    fun requiresUnlock(): Boolean = isPinEnabled() && !isUnlocked

    fun lockNow() {
        isUnlocked = false
    }

    fun markUnlocked() {
        isUnlocked = true
        config.pinFailedAttempts = 0
        config.pinLockoutUntilMs = 0L
    }

    fun remainingLockoutSeconds(nowMs: Long = System.currentTimeMillis()): Long {
        val until = config.pinLockoutUntilMs
        return if (until > nowMs) ((until - nowMs + 999) / 1000) else 0L
    }

    fun setPin(newPin: String) {
        require(newPin.length in 4..6 && newPin.all { it.isDigit() }) {
            "PIN must be 4 to 6 digits"
        }
        val salt = PinCrypto.generateSalt()
        config.pinSalt = salt
        config.pinHash = PinCrypto.hashPin(newPin, salt)
        config.pinEnabled = true
        markUnlocked()
    }

    fun disablePin() {
        config.pinEnabled = false
        config.pinHash = ""
        config.pinSalt = ""
        config.pinFailedAttempts = 0
        config.pinLockoutUntilMs = 0L
        isUnlocked = true
    }

    fun verifyPin(candidate: String, nowMs: Long = System.currentTimeMillis()): VerifyResult {
        val lockRem = remainingLockoutSeconds(nowMs)
        if (lockRem > 0L) return VerifyResult.LockedOut(lockRem)

        val expected = config.pinHash
        val salt = config.pinSalt
        if (expected.isEmpty() || salt.isEmpty()) {
            markUnlocked()
            return VerifyResult.Success
        }

        val actual = PinCrypto.hashPin(candidate, salt)
        return if (PinCrypto.constantTimeEquals(actual, expected)) {
            markUnlocked()
            VerifyResult.Success
        } else {
            val fails = config.pinFailedAttempts + 1
            config.pinFailedAttempts = fails
            if (fails >= 5) {
                config.pinLockoutUntilMs = nowMs + 30_000L
                config.pinFailedAttempts = 0
                VerifyResult.LockedOut(30L)
            } else {
                VerifyResult.WrongPin(5 - fails)
            }
        }
    }

    sealed class VerifyResult {
        object Success : VerifyResult()
        data class WrongPin(val attemptsLeft: Int) : VerifyResult()
        data class LockedOut(val secondsRemaining: Long) : VerifyResult()
    }
}
