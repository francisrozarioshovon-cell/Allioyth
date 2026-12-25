package com.allioyth.forward

import com.allioyth.forward.engine.CardFormatter
import com.allioyth.forward.engine.CallerSource
import com.allioyth.forward.engine.DeviceTelemetry
import com.allioyth.forward.engine.NotificationClassifier
import com.allioyth.forward.engine.ResolvedCaller
import com.allioyth.forward.security.PinCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AllioythEngineTest {

    @Test
    fun minimalFooter_hidesBatteryWhenNormal_showsWhenLowOrCharging() {
        val normal = CardFormatter.minimalFooter(DeviceTelemetry("Honor 8A", 82, false))
        assertEquals("<i>Honor 8A</i>", normal)

        val low = CardFormatter.minimalFooter(DeviceTelemetry("Honor 8A", 24, false))
        assertEquals("<i>Honor 8A  ·  🪫 24%</i>", low)

        val charging = CardFormatter.minimalFooter(DeviceTelemetry("Honor 8A", 68, true))
        assertEquals("<i>Honor 8A  ·  ⚡ 68%</i>", charging)
    }

    @Test
    fun quietHours_handlesNormalAndOvernightWrap() {
        // 00:00 to 07:00
        assertTrue(CardFormatter.isQuietHour(true, 0, 7, 3))
        assertFalse(CardFormatter.isQuietHour(true, 0, 7, 7))
        assertFalse(CardFormatter.isQuietHour(true, 0, 7, 14))

        // Overnight wrap 23:00 to 06:00
        assertTrue(CardFormatter.isQuietHour(true, 23, 6, 23))
        assertTrue(CardFormatter.isQuietHour(true, 23, 6, 2))
        assertFalse(CardFormatter.isQuietHour(true, 23, 6, 12))

        // Disabled
        assertFalse(CardFormatter.isQuietHour(false, 0, 7, 3))
    }

    @Test
    fun tidyLinks_stripsTrackingParamsAndPreservesProseQuestionMark() {
        val text = "Dinner at 9? Check https://example.com/item?id=42&utm_source=wa&fbclid=xyz!"
        val html = CardFormatter.tidyLinksHtml(text)
        assertTrue(html.contains("Dinner at 9?"))
        assertTrue(html.contains("href=\"https://example.com/item?id=42\""))
        assertFalse(html.contains("utm_source"))
        assertFalse(html.contains("fbclid"))
        assertTrue(html.endsWith("🔗 Open Link</a>!"))
    }

    @Test
    fun missedCallMarkup_normalizesBdNumberAndAddsButtons() {
        val kb = CardFormatter.missedCallMarkup("01712-345678")
        assertNotNull(kb)
        val row = kb!!.getJSONArray("inline_keyboard").getJSONArray(0)
        assertEquals("https://wa.me/8801712345678", row.getJSONObject(0).getString("url"))
        assertEquals("lookup 01712345678", row.getJSONObject(1).getString("callback_data"))

        assertNull(CardFormatter.missedCallMarkup("Unknown Caller"))
    }

    @Test
    fun formatVoiceCard_formatsEnglishSummaryInItalics() {
        val card = CardFormatter.formatVoiceCard(
            appName = "WhatsApp",
            senderHtml = "👤 <b>Rahim</b>",
            duration = "0:14",
            transcript = "আমি আসছি\nEN: I am coming",
            engineLabel = "Gemini Flash",
            telemetry = DeviceTelemetry("Y5p", 75, false)
        )
        assertTrue(card.contains("🎤 <b>VOICE NOTE</b>"))
        assertTrue(card.contains("<code>0:14</code>"))
        assertTrue(card.contains("আমি আসছি"))
        assertTrue(card.contains("<i>🇬🇧 I am coming</i>"))
        assertTrue(card.contains("Gemini Flash"))
    }

    @Test
    fun classifier_detectsOtpAndMoneySpotlight() {
        val res = NotificationClassifier.classify(
            pkg = "com.android.mms",
            appName = "Messages",
            title = "bKash",
            body = "Your bKash verification code is 482910 for Cash Out of Tk 5,000.00"
        )
        assertTrue(res.allowed)
        assertTrue(res.isOtp)
        assertEquals("OTP", res.tag)
        assertEquals("482910", res.otpCode)
        assertEquals("Tk 5,000.00", res.moneyText)
    }

    @Test
    fun classifier_blocksYouTubePromoAndSummaryNoise() {
        val yt = NotificationClassifier.classify("com.google.android.youtube", "YouTube", "Channel", "New video uploaded")
        assertFalse(yt.allowed)
        assertEquals("drop_noise", yt.dropReason)

        val promo = NotificationClassifier.classify("com.android.mms", "Messages", "GP Offer", "Get 5GB bonus pack dial *121*5#")
        assertFalse(promo.allowed)
        assertEquals("drop_promo", promo.dropReason)

        val summary = NotificationClassifier.classify("com.whatsapp", "WhatsApp", "WhatsApp", "5 new messages from 2 chats")
        assertFalse(summary.allowed)
        assertEquals("drop_noise", summary.dropReason)
    }

    @Test
    fun classifier_respectsVipOverrideAndMuteRegex() {
        val muted = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Spam Group (3 messages)",
            body = "Hello everyone",
            muteRegex = "Spam Group"
        )
        assertFalse(muted.allowed)
        assertEquals("drop_muted", muted.dropReason)

        val vip = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Mom (2 messages)",
            body = "Special offer at market",
            vipRegex = "Mom"
        )
        assertTrue(vip.allowed)
        assertTrue(vip.isVip)
        assertEquals("Mom", vip.cleanTitle)
    }

    @Test
    fun classifier_detectsWhatsAppVoiceNote() {
        val res = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Rahim",
            body = "🎤 Voice message (0:18)"
        )
        assertTrue(res.allowed)
        assertTrue(res.isVoiceNote)
        assertEquals("0:18", res.voiceDuration)
    }

    @Test
    fun pinCrypto_hashesDeterministicallyAndVerifiesConstantTime() {
        val salt1 = PinCrypto.generateSalt()
        val salt2 = PinCrypto.generateSalt()
        assertNotEquals(salt1, salt2)

        val h1 = PinCrypto.hashPin("2580", salt1)
        val h2 = PinCrypto.hashPin("2580", salt1)
        val wrong = PinCrypto.hashPin("2581", salt1)
        val diffSalt = PinCrypto.hashPin("2580", salt2)

        assertTrue(PinCrypto.constantTimeEquals(h1, h2))
        assertFalse(PinCrypto.constantTimeEquals(h1, wrong))
        assertFalse(PinCrypto.constantTimeEquals(h1, diffSalt))
    }

    @Test
    fun callerFormatter_handlesTruecallerSpamAndNormal() {
        val spam = CardFormatter.formatCallerHtml(
            ResolvedCaller("Telemarketer", "01700000000", CallerSource.TRUECALLER, "Grameenphone", 14)
        )
        assertTrue(spam.contains("🚨 <b>SPAM</b>"))
        assertTrue(spam.contains("Score 14"))
        assertTrue(spam.contains("Grameenphone"))
    }

    @Test
    fun bidiWrappedPhoneNumber_isRecognizedAndCleaned() {
        val bidiNum = "\u202A+880 1712-345678\u202C"
        assertTrue(CardFormatter.isPhoneLike(bidiNum))
        assertEquals("+880 1712-345678", CardFormatter.stripBidi(bidiNum))
    }

    @Test
    fun unknownTitleWithNumberInBody_extractsNumberAndNeverRendersUnknown() {
        assertTrue(CardFormatter.isGenericOrUnknownSender("Unknown"))
        assertTrue(CardFormatter.isGenericOrUnknownSender("Missed call"))
        val num = CardFormatter.extractPhoneNumber("Missed call from \u202A+8801712345678\u202C at 10:15 AM")
        assertEquals("+8801712345678", num)

        // Unsaved number -> shows phone number, NOT "Unknown"
        val unsaved = ResolvedCaller(num!!, num, CallerSource.NONE)
        val unsavedHtml = CardFormatter.formatNotifSenderHtml("Unknown", "SMS", unsaved)
        assertEquals("📞 <code>+8801712345678</code>", unsavedHtml)

        // Saved in Google Contacts -> shows saved Contact Name + number
        val saved = ResolvedCaller("Rahim", num, CallerSource.CONTACTS)
        val savedHtml = CardFormatter.formatNotifSenderHtml("Unknown", "SMS", saved)
        assertEquals("👤 <b>Rahim</b>  <code>+8801712345678</code>", savedHtml)
    }

    @Test
    fun contactCandidates_coverBangladeshFormats() {
        val c1 = com.allioyth.forward.engine.ContactsHelper.buildNumberCandidates("\u202A01712345678\u202C")
        assertTrue(c1.contains("+8801712345678"))
        assertTrue(c1.contains("01712345678"))

        val c2 = com.allioyth.forward.engine.ContactsHelper.buildNumberCandidates("+8801712345678")
        assertTrue(c2.contains("01712345678"))
    }

    @Test
    fun configBackupCrypto_roundTripsAndRejectsWrongPassphrase() {
        val sample = """{"bot_token":"123:ABC","chat_id":"1234567890","quiet_enabled":true}"""
        val enc = com.allioyth.forward.security.ConfigBackupCrypto.encrypt(sample, "MySecret2026")
        assertFalse(enc.contains("123:ABC"))
        val dec = com.allioyth.forward.security.ConfigBackupCrypto.decrypt(enc, "MySecret2026")
        assertEquals(sample, dec)

        var failed = false
        try {
            com.allioyth.forward.security.ConfigBackupCrypto.decrypt(enc, "WrongPass")
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun classifier_honorsVisualAppFilterMutedAndVipPackages() {
        val muted = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Friend",
            body = "Hey there",
            mutedPackages = setOf("com.whatsapp")
        )
        assertFalse(muted.allowed)
        assertEquals("drop_muted", muted.dropReason)

        val vipCustom = NotificationClassifier.classify(
            pkg = "com.custom.deliveryapp",
            appName = "Delivery",
            title = "Courier",
            body = "Arriving outside now",
            vipPackages = setOf("com.custom.deliveryapp")
        )
        assertTrue(vipCustom.allowed)
        assertTrue(vipCustom.isVip)
        assertEquals("IMPORTANT", vipCustom.tag)
    }

    @Test
    fun classifier_detectsWhatsAppPhotoAndDocument() {
        val photo = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Rahim",
            body = "📷 Photo"
        )
        assertTrue(photo.allowed)
        assertTrue(photo.isWaPhoto)
        assertFalse(photo.isWaDoc)

        val bnPhoto = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Mom",
            body = "📷 ছবি"
        )
        assertTrue(bnPhoto.allowed)
        assertTrue(bnPhoto.isWaPhoto)

        val doc = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Office",
            body = "📄 Invoice_2026.pdf (2 pages)"
        )
        assertTrue(doc.allowed)
        assertTrue(doc.isWaDoc)
        assertFalse(doc.isWaPhoto)
    }

    @Test
    fun cardFormatter_v13UiHeadersChevronsDualSimAndTranslation() {
        assertEquals("🔐 <b>OTP · BANK</b>  ·  <i>Messages</i>", CardFormatter.appHeader("Messages", "OTP"))
        assertEquals("🔔 <b>PRIORITY</b>  ·  <i>Delivery</i>", CardFormatter.appHeader("Delivery", "IMPORTANT"))
        assertEquals("👥 <b>Family</b>  ›  <i>Mom</i>", CardFormatter.formatNotifSenderHtml("Family: Mom", "CHAT", null))

        val simFooter = CardFormatter.minimalFooter(DeviceTelemetry("Honor 8A", 74, true), "SIM 1 · GP")
        assertEquals("<i>Honor 8A  ·  SIM 1 · GP  ·  ⚡ 74%</i>", simFooter)

        val simNormal = CardFormatter.minimalFooter(DeviceTelemetry("Honor 8A", 80, false), "SIM 1 · GP")
        assertEquals("<i>Honor 8A  ·  SIM 1 · GP</i>", simNormal)

        assertTrue(CardFormatter.needsTranslation("আপনি কেমন আছেন?"))
        assertTrue(CardFormatter.needsTranslation("مرحبا كيف حالك"))
        assertFalse(CardFormatter.needsTranslation("Meeting at 5 PM tomorrow"))
        assertFalse(CardFormatter.needsTranslation("hi"))
    }

    @Test
    fun cardFormatter_v13InlineMarkupsForMuteUnmuteAndCleanup() {
        val muteKb = CardFormatter.muteCardMarkup("Spam Group")
        assertNotNull(muteKb)
        val muteBtn = muteKb!!.getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0)
        assertEquals("🔇 Mute", muteBtn.getString("text"))
        assertEquals("mutecard Spam Group", muteBtn.getString("callback_data"))

        val unmuteKb = CardFormatter.unmuteCardMarkup("Spam Group")
        assertNotNull(unmuteKb)
        val unmuteBtn = unmuteKb!!.getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0)
        assertEquals("🔔 Unmute", unmuteBtn.getString("text"))
        assertEquals("unmute Spam Group", unmuteBtn.getString("callback_data"))

        val cleanKb = CardFormatter.cleanupConfirmMarkup(30)
        val cleanBtn = cleanKb.getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0)
        assertEquals("🧹 Clean Files Older Than 30d", cleanBtn.getString("text"))
        assertEquals("cleanup confirm 30", cleanBtn.getString("callback_data"))
    }

    @Test
    fun classifier_detectsCaptionedMediaMimeTypesAndBengaliVariants() {
        // Photo with text caption only (no camera emoji), identified via MessagingStyle dataMimeType
        val captionedPhoto = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Rahim",
            body = "Check this receipt please",
            mediaMimeType = "image/jpeg"
        )
        assertTrue(captionedPhoto.allowed)
        assertTrue(captionedPhoto.isWaPhoto)

        // Group-prefixed photo & PDF page count
        val grpPhoto = NotificationClassifier.classify(
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Family",
            body = "Mom: Photo"
        )
        assertTrue(grpPhoto.allowed)
        assertTrue(grpPhoto.isWaPhoto)

        val pdfPages = NotificationClassifier.classify(
            pkg = "com.whatsapp.w4b",
            appName = "WhatsApp Business",
            title = "Accounts",
            body = "Statement (3 pages)"
        )
        assertTrue(pdfPages.allowed)
        assertTrue(pdfPages.isWaDoc)

        // Both Bengali Unicode spellings of "voice message" (ভয়েস vs ভয়েস)
        val bnVoice1 = NotificationClassifier.classify("com.whatsapp", "WhatsApp", "Mom", "ভয়েস মেসেজ (0:22)")
        assertTrue(bnVoice1.allowed && bnVoice1.isVoiceNote)
        assertEquals("0:22", bnVoice1.voiceDuration)

        val bnVoice2 = NotificationClassifier.classify("com.whatsapp", "WhatsApp", "Mom", "ভয়েস মেসেজ (0:09)")
        assertTrue(bnVoice2.allowed && bnVoice2.isVoiceNote)
        assertEquals("0:09", bnVoice2.voiceDuration)
    }

    @Test
    fun appUpdateManager_parsesManifestVerifiesSha256AndUpdateMarkup() {
        val raw = """
            {
              "versionCode": 7,
              "versionName": "1.4.1",
              "apkUrl": "https://drive.usercontent.google.com/download?id=abc123&export=download&confirm=t",
              "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
              "changelog": "• OTA update test"
            }
        """.trimIndent()
        val manifest = com.allioyth.forward.update.AppUpdateManager.parseManifest(raw)
        assertNotNull(manifest)
        assertEquals(7, manifest!!.versionCode)
        assertEquals("1.4.1", manifest.versionName)
        assertTrue(com.allioyth.forward.update.AppUpdateManager.isUpdateAvailable(manifest, 6))
        assertFalse(com.allioyth.forward.update.AppUpdateManager.isUpdateAvailable(manifest, 7))

        // Rejects non-HTTPS or HTML error responses
        assertNull(com.allioyth.forward.update.AppUpdateManager.parseManifest("<html>Drive Login</html>"))
        assertNull(com.allioyth.forward.update.AppUpdateManager.parseManifest("""{"versionCode":7,"versionName":"1.4.1","apkUrl":"http://insecure.example/a.apk"}"""))

        // SHA-256 + ZIP magic verification on a real temp file
        val tmp = java.io.File.createTempFile("allioyth_test_", ".apk")
        try {
            val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(128) { 0x42 }
            tmp.writeBytes(payload)
            assertTrue(com.allioyth.forward.update.AppUpdateManager.hasZipMagic(tmp))
            val digest = com.allioyth.forward.update.AppUpdateManager.computeSha256(tmp)
            assertTrue(com.allioyth.forward.update.AppUpdateManager.verifySha256(tmp, digest))
            assertFalse(com.allioyth.forward.update.AppUpdateManager.verifySha256(tmp, "0000deadbeef"))
        } finally {
            tmp.delete()
        }

        val updKb = CardFormatter.updateNowMarkup("1.4.1")
        val updBtn = updKb.getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0)
        assertEquals("⬇️ Download & Install v1.4.1", updBtn.getString("text"))
        assertEquals("update now", updBtn.getString("callback_data"))
    }
}





