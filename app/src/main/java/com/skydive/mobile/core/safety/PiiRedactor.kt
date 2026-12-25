package com.skydive.mobile.core.safety

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiRect

/**
 * Output of [PiiRedactor.redact]: sanitized snapshot plus screen-clamped pixel rectangles
 * padded by at least [PiiRedactor.MIN_PADDING_PX] for JPEG-safe visual masking.
 */
data class RedactedSnapshot(
    val snapshot: ScreenSnapshot,
    val redactionRects: List<UiRect>,
    val redactedCount: Int,
)

/**
 * Result of redacting a single text string.
 */
data class RedactedTextResult(
    val text: String,
    val redacted: Boolean,
    val matchCount: Int,
)

/**
 * On-device pure-Kotlin PII redactor and untrusted-text sanitizer.
 *
 * Defenses enforced:
 * 1. Strips zero-width and BiDi control characters (`\u200B-\u200F`, `\u202A-\u202E`, `\u2060`, `\u2066-\u2069`, `\uFEFF`, `\u00AD`).
 * 2. Iteratively escapes `<untrusted_screen_data>` / `</untrusted_screen_data>` delimiters (case-insensitive & nested-tag safe).
 * 3. Hard-masks `isPassword` / `isSensitive` nodes completely.
 * 4. Redacts Luhn-valid 13–19 digit PANs, 12-digit Aadhaar/IDs, CVV/CVC, 4–8 digit OTP/PINs near context,
 *    SSNs, API/Bearer/JWT secrets (`sk-...`, `gsk_...`, `aato_...`, `Bearer ...`, `eyJ...`), emails, and international phones.
 * 5. Emits `>=8px` padded visual redaction rects clamped to viewport bounds to defeat JPEG 8×8 DCT bleed.
 */
class PiiRedactor {

    fun redact(
        snapshot: ScreenSnapshot,
        paddingPx: Int = DEFAULT_PADDING_PX,
    ): RedactedSnapshot {
        val effectivePad = paddingPx.coerceAtLeast(MIN_PADDING_PX)
        val maxW = snapshot.screenWidth.coerceAtLeast(1)
        val maxH = snapshot.screenHeight.coerceAtLeast(1)

        val redactionRects = mutableListOf<UiRect>()
        var redactedCount = 0

        val sanitizedNodes = snapshot.nodes.map { node ->
            if (node.isPassword || node.isSensitive) {
                redactedCount++
                redactionRects.add(padAndClamp(node.bounds, effectivePad, maxW, maxH))
                node.copy(
                    text = MASK_SENSITIVE,
                    contentDesc = if (node.contentDesc.isNotBlank()) MASK_SENSITIVE else "",
                    hint = if (node.hint.isNotBlank()) MASK_SENSITIVE else "",
                    stateDesc = if (node.stateDesc.isNotBlank()) MASK_SENSITIVE else "",
                )
            } else {
                val textRes = redactText(node.text)
                val descRes = redactText(node.contentDesc)
                val hintRes = redactText(node.hint)
                val stateRes = redactText(node.stateDesc)

                val totalMatches = textRes.matchCount + descRes.matchCount + hintRes.matchCount + stateRes.matchCount
                if (totalMatches > 0) {
                    redactedCount += totalMatches
                    redactionRects.add(padAndClamp(node.bounds, effectivePad, maxW, maxH))
                }

                node.copy(
                    text = textRes.text,
                    contentDesc = descRes.text,
                    hint = hintRes.text,
                    stateDesc = stateRes.text,
                )
            }
        }

        return RedactedSnapshot(
            snapshot = snapshot.copy(nodes = sanitizedNodes),
            redactionRects = redactionRects,
            redactedCount = redactedCount,
        )
    }

    fun redactText(raw: String): RedactedTextResult {
        if (raw.isEmpty()) return RedactedTextResult(raw, redacted = false, matchCount = 0)

        var current = escapeUntrustedDelimiters(stripInvisibleChars(raw))
        var matches = 0

        // 1. JWT tokens (three base64url segments starting with eyJ).
        current = JWT_REGEX.replace(current) {
            matches++
            MASK_JWT
        }

        // 2. Bearer tokens and API keys (sk-..., gsk_..., aato_..., ghp_..., AIza...).
        current = BEARER_REGEX.replace(current) { mr ->
            matches++
            "${mr.groupValues[1]}$MASK_TOKEN"
        }
        current = API_KEY_REGEX.replace(current) {
            matches++
            MASK_TOKEN
        }

        // 3. Luhn-valid 13-19 digit payment card numbers (PAN) — run BEFORE 12-digit IDs!
        current = CARD_CANDIDATE_REGEX.replace(current) { mr ->
            val candidate = mr.value
            val digits = candidate.filter { it.isDigit() }
            if (digits.length in 13..19 && isValidLuhn(digits)) {
                matches++
                MASK_CARD
            } else {
                candidate
            }
        }

        // 4. US SSN (XXX-XX-XXXX).
        current = SSN_REGEX.replace(current) {
            matches++
            MASK_SSN
        }

        // 5. 12-digit national IDs / Aadhaar (XXXX XXXX XXXX or XXXXXXXXXXXX).
        current = AADHAAR_12_REGEX.replace(current) {
            matches++
            MASK_ID
        }

        // 6. CVV / CVC near label.
        current = CVV_REGEX.replace(current) { mr ->
            matches++
            "${mr.groupValues[1]}${mr.groupValues[2]}$MASK_CVV"
        }

        // 7. 4-8 digit OTP / verification code / PIN near context.
        current = OTP_AFTER_LABEL_REGEX.replace(current) { mr ->
            matches++
            "${mr.groupValues[1]}${mr.groupValues[2]}$MASK_OTP"
        }
        current = OTP_BEFORE_LABEL_REGEX.replace(current) { mr ->
            matches++
            "$MASK_OTP${mr.groupValues[2]}"
        }

        // 8. Email addresses.
        current = EMAIL_REGEX.replace(current) {
            matches++
            MASK_EMAIL
        }

        // 9. International E.164 / spaced phone numbers (+<cc> ... with 8-15 total digits).
        current = INTL_PHONE_REGEX.replace(current) { mr ->
            val candidate = mr.value
            val digits = candidate.filter { it.isDigit() }
            if (digits.length in 8..15) {
                matches++
                MASK_PHONE
            } else {
                candidate
            }
        }

        return RedactedTextResult(
            text = current,
            redacted = matches > 0,
            matchCount = matches,
        )
    }

    private fun padAndClamp(rect: UiRect, paddingPx: Int, screenWidth: Int, screenHeight: Int): UiRect {
        val left = (rect.left - paddingPx).coerceIn(0, screenWidth)
        val top = (rect.top - paddingPx).coerceIn(0, screenHeight)
        val right = (rect.right + paddingPx).coerceIn(left, screenWidth)
        val bottom = (rect.bottom + paddingPx).coerceIn(top, screenHeight)
        return UiRect(left, top, right, bottom)
    }

    companion object {
        const val MIN_PADDING_PX = 8
        const val DEFAULT_PADDING_PX = 8

        const val MASK_SENSITIVE = "[REDACTED_SENSITIVE]"
        const val MASK_CARD = "[REDACTED_CARD]"
        const val MASK_ID = "[REDACTED_ID]"
        const val MASK_SSN = "[REDACTED_SSN]"
        const val MASK_CVV = "[REDACTED_CVV]"
        const val MASK_OTP = "[REDACTED_OTP]"
        const val MASK_TOKEN = "[REDACTED_TOKEN]"
        const val MASK_JWT = "[REDACTED_JWT]"
        const val MASK_EMAIL = "[REDACTED_EMAIL]"
        const val MASK_PHONE = "[REDACTED_PHONE]"

        private val INVISIBLE_CHARS_REGEX = Regex(
            "[\u200B-\u200F\u202A-\u202E\u2060\u2066-\u2069\uFEFF\u00AD]",
        )

        private val UNTRUSTED_TAG_REGEX = Regex(
            "<(\\s*/?\\s*untrusted_screen_data\\s*)>",
            RegexOption.IGNORE_CASE,
        )

        private val JWT_REGEX = Regex(
            "\\beyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\b",
        )

        private val BEARER_REGEX = Regex(
            "(?i)(\\bBearer\\s+)([A-Za-z0-9._~+/=-]{8,})",
        )

        private val API_KEY_REGEX = Regex(
            "\\b(?:sk-[A-Za-z0-9_-]{12,}|gsk_[A-Za-z0-9_-]{12,}|aato_[A-Za-z0-9_-]{10,}|ghp_[A-Za-z0-9]{16,}|AIza[A-Za-z0-9_-]{20,})\\b",
        )

        private val CARD_CANDIDATE_REGEX = Regex(
            "(?<!\\d)(?:\\d[\\s-]?){13,19}(?!\\d)",
        )

        private val SSN_REGEX = Regex(
            "\\b\\d{3}-\\d{2}-\\d{4}\\b",
        )

        private val AADHAAR_12_REGEX = Regex(
            "(?<!\\d)(?<!\\d[\\s-])\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}(?![\\s-]?\\d)",
        )

        private val CVV_REGEX = Regex(
            "(?i)(\\b(?:cvv2?|cvc|security\\s*code)\\b)(\\s*[:=#-]?\\s*)(\\d{3,4})\\b",
        )

        private val OTP_AFTER_LABEL_REGEX = Regex(
            "(?i)(\\b(?:otp|one[- ]time\\s*(?:passcode|password|code)?|verification\\s*code|verify\\s*code|auth(?:entication)?\\s*code|passcode|pin|2fa\\s*code|code)\\b)(\\s*(?:is|:|=|#|-)?\\s*)(\\d{4,8})\\b",
        )

        private val OTP_BEFORE_LABEL_REGEX = Regex(
            "(?i)\\b(\\d{4,8})(\\s+(?:is\\s+(?:your\\s+)?)?(?:otp|verification\\s*code|passcode|pin|one[- ]time\\s*code)\\b)",
        )

        private val EMAIL_REGEX = Regex(
            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b",
        )

        private val INTL_PHONE_REGEX = Regex(
            "\\+\\d{1,3}[\\s-]?(?:\\(?\\d{2,5}\\)?[\\s-]?){2,4}\\d{2,5}\\b",
        )

        /**
         * Strips zero-width, BiDi override/isolate, BOM, and soft-hyphen characters.
         */
        fun stripInvisibleChars(input: String): String {
            if (input.isEmpty()) return input
            return INVISIBLE_CHARS_REGEX.replace(input, "")
        }

        /**
         * Escapes `<untrusted_screen_data>` and `</untrusted_screen_data>` tags iteratively
         * so nested or uppercase tag breakouts cannot survive.
         */
        fun escapeUntrustedDelimiters(input: String): String {
            if (input.isEmpty()) return input
            var result = input
            var iterations = 0
            while (iterations < 8) {
                val replaced = UNTRUSTED_TAG_REGEX.replace(result) { mr ->
                    "[${mr.groupValues[1].trim()}]"
                }
                if (replaced == result) break
                result = replaced
                iterations++
            }
            return result
        }

        /**
         * Safely wraps arbitrary untrusted screen content in canonical delimiters.
         */
        fun wrapUntrustedScreenData(raw: String): String {
            val cleaned = escapeUntrustedDelimiters(stripInvisibleChars(raw))
            return "<untrusted_screen_data>\n$cleaned\n</untrusted_screen_data>"
        }

        /**
         * Standard Luhn mod-10 checksum validation for 13–19 digit PANs.
         */
        fun isValidLuhn(digits: String): Boolean {
            if (digits.length !in 13..19) return false
            if (digits.any { !it.isDigit() }) return false
            var sum = 0
            var doubleDigit = false
            for (i in digits.length - 1 downTo 0) {
                var d = digits[i] - '0'
                if (doubleDigit) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                doubleDigit = !doubleDigit
            }
            return sum % 10 == 0
        }
    }
}
