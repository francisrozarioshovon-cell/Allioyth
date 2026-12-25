package com.allioyth.forward.ui

import android.animation.ObjectAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.allioyth.forward.AllioythApp
import com.allioyth.forward.R
import com.allioyth.forward.databinding.ActivityPinLockBinding
import com.allioyth.forward.security.PinManager

class PinLockActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPinLockBinding
    private val config by lazy { AllioythApp.instance.config }
    private val pinManager by lazy { AllioythApp.instance.pinManager }
    private val handler = Handler(Looper.getMainLooper())

    private var mode: String = MODE_UNLOCK
    private var step: Int = STEP_UNLOCK
    private var firstNewPin: String = ""
    private var biometricAutoPrompted = false
    private val buffer = StringBuilder()

    private lateinit var dots: List<View>

    private val lockoutTicker = object : Runnable {
        override fun run() {
            val rem = pinManager.remainingLockoutSeconds()
            if (rem > 0L) {
                binding.tvPinError.text = "Too many attempts. Try again in ${rem}s"
                setKeypadEnabled(false)
                handler.postDelayed(this, 500L)
            } else {
                binding.tvPinError.text = ""
                setKeypadEnabled(true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        binding = ActivityPinLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_UNLOCK
        step = when (mode) {
            MODE_SETUP -> if (pinManager.isPinEnabled()) STEP_VERIFY_OLD else STEP_ENTER_NEW
            MODE_DISABLE -> STEP_DISABLE_VERIFY
            else -> STEP_UNLOCK
        }

        dots = listOf(
            binding.pinDot0, binding.pinDot1, binding.pinDot2,
            binding.pinDot3, binding.pinDot4, binding.pinDot5
        )

        setupKeypad()
        setupBiometrics()
        updateHeaderForStep()
        refreshDots()

        if (mode == MODE_UNLOCK) {
            binding.btnPinCancel.visibility = View.GONE
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    moveTaskToBack(true)
                }
            })
        } else {
            binding.btnPinCancel.visibility = View.VISIBLE
            binding.btnPinCancel.setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkLockout()
        if (mode == MODE_UNLOCK && !biometricAutoPrompted && canUseBiometrics() && pinManager.remainingLockoutSeconds() == 0L) {
            biometricAutoPrompted = true
            handler.postDelayed({ launchBiometricPrompt() }, 180L)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(lockoutTicker)
    }

    private fun canUseBiometrics(): Boolean {
        if (!config.biometricEnabled || mode != MODE_UNLOCK) return false
        val bm = BiometricManager.from(this)
        val res = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
        return res == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun setupBiometrics() {
        if (canUseBiometrics()) {
            binding.btnBiometricUnlock.visibility = View.VISIBLE
            binding.btnBiometricUnlock.setOnClickListener {
                if (pinManager.remainingLockoutSeconds() == 0L) {
                    launchBiometricPrompt()
                }
            }
        } else {
            binding.btnBiometricUnlock.visibility = View.GONE
        }
    }

    private fun launchBiometricPrompt() {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                pinManager.markUnlocked()
                setResult(RESULT_OK)
                finish()
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Allioyth")
            .setSubtitle("Verify your fingerprint or biometrics")
            .setNegativeButtonText("Use PIN")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .build()
        runCatching { prompt.authenticate(info) }
    }

    private fun setupKeypad() {
        val digitButtons = listOf(
            binding.btnKey0 to "0", binding.btnKey1 to "1", binding.btnKey2 to "2",
            binding.btnKey3 to "3", binding.btnKey4 to "4", binding.btnKey5 to "5",
            binding.btnKey6 to "6", binding.btnKey7 to "7", binding.btnKey8 to "8",
            binding.btnKey9 to "9"
        )
        for ((btn, digit) in digitButtons) {
            btn.setOnClickListener { onDigitPressed(digit) }
        }
        binding.btnKeyBack.setOnClickListener {
            if (buffer.isNotEmpty()) {
                buffer.deleteCharAt(buffer.length - 1)
                binding.tvPinError.text = ""
                refreshDots()
            }
        }
        binding.btnKeyBack.setOnLongClickListener {
            buffer.clear()
            binding.tvPinError.text = ""
            refreshDots()
            true
        }
        binding.btnKeySubmit.setOnClickListener { onSubmitPressed() }
    }

    private fun setKeypadEnabled(enabled: Boolean) {
        val keys = listOf(
            binding.btnKey0, binding.btnKey1, binding.btnKey2, binding.btnKey3,
            binding.btnKey4, binding.btnKey5, binding.btnKey6, binding.btnKey7,
            binding.btnKey8, binding.btnKey9, binding.btnKeyBack, binding.btnKeySubmit
        )
        for (k in keys) {
            k.isEnabled = enabled
            k.alpha = if (enabled) 1.0f else 0.4f
        }
    }

    private fun checkLockout() {
        handler.removeCallbacks(lockoutTicker)
        if (pinManager.remainingLockoutSeconds() > 0L) {
            handler.post(lockoutTicker)
        } else {
            setKeypadEnabled(true)
        }
    }

    private fun onDigitPressed(digit: String) {
        if (pinManager.remainingLockoutSeconds() > 0L) return
        if (buffer.length >= 6) return
        buffer.append(digit)
        binding.tvPinError.text = ""
        refreshDots()
    }

    private fun onSubmitPressed() {
        if (pinManager.remainingLockoutSeconds() > 0L) return
        val entered = buffer.toString()
        if (entered.length < 4) {
            showError("Enter 4 to 6 digits")
            return
        }

        when (step) {
            STEP_UNLOCK -> {
                when (val res = pinManager.verifyPin(entered)) {
                    is PinManager.VerifyResult.Success -> {
                        setResult(RESULT_OK)
                        finish()
                    }
                    is PinManager.VerifyResult.WrongPin -> {
                        buffer.clear()
                        refreshDots()
                        showError("Incorrect PIN (${res.attemptsLeft} attempts left)")
                    }
                    is PinManager.VerifyResult.LockedOut -> {
                        buffer.clear()
                        refreshDots()
                        checkLockout()
                        shakeDots()
                    }
                }
            }
            STEP_VERIFY_OLD -> {
                when (val res = pinManager.verifyPin(entered)) {
                    is PinManager.VerifyResult.Success -> {
                        buffer.clear()
                        step = STEP_ENTER_NEW
                        binding.tvPinError.text = ""
                        updateHeaderForStep()
                        refreshDots()
                    }
                    is PinManager.VerifyResult.WrongPin -> {
                        buffer.clear()
                        refreshDots()
                        showError("Incorrect current PIN (${res.attemptsLeft} left)")
                    }
                    is PinManager.VerifyResult.LockedOut -> {
                        buffer.clear()
                        refreshDots()
                        checkLockout()
                        shakeDots()
                    }
                }
            }
            STEP_ENTER_NEW -> {
                firstNewPin = entered
                buffer.clear()
                step = STEP_CONFIRM_NEW
                binding.tvPinError.text = ""
                updateHeaderForStep()
                refreshDots()
            }
            STEP_CONFIRM_NEW -> {
                if (entered == firstNewPin) {
                    pinManager.setPin(entered)
                    Toast.makeText(this, "App PIN saved", Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    firstNewPin = ""
                    buffer.clear()
                    step = STEP_ENTER_NEW
                    updateHeaderForStep()
                    refreshDots()
                    showError("PINs did not match. Try again.")
                }
            }
            STEP_DISABLE_VERIFY -> {
                when (val res = pinManager.verifyPin(entered)) {
                    is PinManager.VerifyResult.Success -> {
                        pinManager.disablePin()
                        Toast.makeText(this, "App PIN disabled", Toast.LENGTH_SHORT).show()
                        setResult(RESULT_OK)
                        finish()
                    }
                    is PinManager.VerifyResult.WrongPin -> {
                        buffer.clear()
                        refreshDots()
                        showError("Incorrect PIN (${res.attemptsLeft} left)")
                    }
                    is PinManager.VerifyResult.LockedOut -> {
                        buffer.clear()
                        refreshDots()
                        checkLockout()
                        shakeDots()
                    }
                }
            }
        }
    }

    private fun updateHeaderForStep() {
        when (step) {
            STEP_UNLOCK -> {
                binding.tvPinTitle.text = "Vault Locked"
                binding.tvPinSubtitle.text = "Enter your PIN and tap ✓ to unlock"
            }
            STEP_VERIFY_OLD -> {
                binding.tvPinTitle.text = "Verify Current PIN"
                binding.tvPinSubtitle.text = "Enter your existing PIN to change it"
            }
            STEP_ENTER_NEW -> {
                binding.tvPinTitle.text = "Create App PIN"
                binding.tvPinSubtitle.text = "Choose a 4–6 digit PIN and tap ✓"
            }
            STEP_CONFIRM_NEW -> {
                binding.tvPinTitle.text = "Confirm New PIN"
                binding.tvPinSubtitle.text = "Re-enter your new PIN and tap ✓"
            }
            STEP_DISABLE_VERIFY -> {
                binding.tvPinTitle.text = "Disable App PIN"
                binding.tvPinSubtitle.text = "Enter your current PIN to disable lock"
            }
        }
    }

    private fun refreshDots() {
        val filledColor = ContextCompat.getColor(this, R.color.accent_blue)
        val emptyColor = ContextCompat.getColor(this, R.color.pin_dot_empty)
        val len = buffer.length
        for (i in dots.indices) {
            val tint = if (i < len) filledColor else emptyColor
            dots[i].backgroundTintList = ColorStateList.valueOf(tint)
            dots[i].scaleX = if (i < len) 1.18f else 1.0f
            dots[i].scaleY = if (i < len) 1.18f else 1.0f
        }
    }

    private fun showError(msg: String) {
        binding.tvPinError.text = msg
        shakeDots()
    }

    private fun shakeDots() {
        ObjectAnimator.ofFloat(
            binding.pinDotsRow,
            "translationX",
            0f, -18f, 18f, -14f, 14f, -8f, 8f, 0f
        ).apply {
            duration = 320L
            start()
        }
    }

    companion object {
        private const val EXTRA_MODE = "mode"
        const val MODE_UNLOCK = "unlock"
        const val MODE_SETUP = "setup"
        const val MODE_DISABLE = "disable"

        private const val STEP_UNLOCK = 0
        private const val STEP_VERIFY_OLD = 1
        private const val STEP_ENTER_NEW = 2
        private const val STEP_CONFIRM_NEW = 3
        private const val STEP_DISABLE_VERIFY = 4

        fun unlockIntent(context: Context): Intent =
            Intent(context, PinLockActivity::class.java).putExtra(EXTRA_MODE, MODE_UNLOCK)

        fun setupIntent(context: Context): Intent =
            Intent(context, PinLockActivity::class.java).putExtra(EXTRA_MODE, MODE_SETUP)

        fun disableIntent(context: Context): Intent =
            Intent(context, PinLockActivity::class.java).putExtra(EXTRA_MODE, MODE_DISABLE)
    }
}
