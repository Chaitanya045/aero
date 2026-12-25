package com.skydive.mobile.core.safety

import java.util.Locale

/**
 * Security classification for foreground Android packages.
 */
enum class AppSecurityCategory {
    NONE,
    BANKING,
    WALLET_UPI,
    AUTHENTICATOR,
    PASSWORD_MANAGER,
}

/**
 * High-precision matcher for banking, UPI/wallet, authenticator, and password-manager apps
 * with explicit false-positive exclusions (`powerbank`, `soundbank`, `wordbank`, `photovault`, etc.).
 */
object BankingAppMatcher {

    /**
     * Returns `true` when [packageName] is a sensitive banking, wallet/UPI, fintech,
     * authenticator, or password-manager app that must pause automation / shield RASP.
     */
    fun isSecurePackage(packageName: String): Boolean =
        classify(packageName) != AppSecurityCategory.NONE

    /**
     * Returns `true` when [packageName] is a payment, fintech, checkout, or banking app
     * (used to guard unlabeled icon taps under financial user goals).
     */
    fun isPaymentOrFintechPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val lower = packageName.lowercase(Locale.ROOT).trim()
        if (isExcludedFalsePositive(lower)) return false
        if (isSecurePackage(lower)) return true
        return PAYMENT_COMMERCE_TOKENS.any { matchesToken(lower, it) }
    }

    /**
     * Classifies [packageName] into its sensitive category, respecting explicit exclusions.
     */
    fun classify(packageName: String): AppSecurityCategory {
        if (packageName.isBlank()) return AppSecurityCategory.NONE
        val lower = packageName.lowercase(Locale.ROOT).trim()

        if (isExcludedFalsePositive(lower)) {
            return AppSecurityCategory.NONE
        }

        if (PASSWORD_MANAGER_MARKERS.any { lower.contains(it) }) {
            return AppSecurityCategory.PASSWORD_MANAGER
        }

        if (AUTHENTICATOR_MARKERS.any { lower.contains(it) }) {
            return AppSecurityCategory.AUTHENTICATOR
        }

        if (WALLET_UPI_MARKERS.any { matchesMarkerOrPrefix(lower, it) }) {
            return AppSecurityCategory.WALLET_UPI
        }

        if (CURATED_BANKING_MARKERS.any { matchesMarkerOrPrefix(lower, it) }) {
            return AppSecurityCategory.BANKING
        }

        if (GENERIC_BANKING_KEYWORDS.any { lower.contains(it) }) {
            return AppSecurityCategory.BANKING
        }

        if (GENERIC_WALLET_KEYWORDS.any { lower.contains(it) }) {
            return AppSecurityCategory.WALLET_UPI
        }

        return AppSecurityCategory.NONE
    }

    fun isExcludedFalsePositive(packageName: String): Boolean {
        val lower = packageName.lowercase(Locale.ROOT).trim()
        return FALSE_POSITIVE_EXCLUSIONS.any { lower.contains(it) }
    }

    private fun matchesMarkerOrPrefix(pkgLower: String, marker: String): Boolean {
        return if (marker.contains('.')) {
            pkgLower.contains(marker)
        } else {
            matchesToken(pkgLower, marker)
        }
    }

    /**
     * Matches either a dot/underscore/hyphen-delimited segment or a long brand compound token (`>= 7` chars),
     * avoiding accidental hits on short dictionary words like `chase`, `citi`, `sbi`, or `wise` inside unrelated
     * words (e.g., `com.example.purchase` must NOT match `chase`, `com.app.otherwise` must NOT match `wise`,
     * `com.app.citizen` must NOT match `citi`, `com.app.isbill` must NOT match `sbi`).
     */
    private fun matchesToken(pkgLower: String, token: String): Boolean {
        val segments = pkgLower.split('.', '_', '-')
        if (segments.any { it == token }) return true
        if (token.length >= 7 && pkgLower.contains(token)) return true
        // Also allow prefix/suffix matches for common bank package conventions like `hdfcbank`, `sbicard`, `icicibank`, `axisbank`, `kotakbank`, `chasebank`, `citimobile`.
        return segments.any { seg ->
            seg.startsWith(token) && (seg.length == token.length || BANKING_SUFFIXES.any { seg.endsWith(it) })
        }
    }

    private val BANKING_SUFFIXES = listOf(
        "bank",
        "pay",
        "card",
        "mobile",
        "app",
        "net",
        "upi",
        "wallet",
        "money",
        "cash",
        "direct",
        "online",
        "retail",
        "corp",
    )

    private val FALSE_POSITIVE_EXCLUSIONS = listOf(
        "powerbank",
        "soundbank",
        "wordbank",
        "photovault",
        "fontbank",
        "batterybank",
        "databank",
        "bloodbank",
        "foodbank",
        "questionbank",
        "memorybank",
        "timebank",
        "codebank",
        "iconbank",
        "audiobank",
        "voicebank",
        "quizbank",
        "testbank",
        "colorbank",
        "imagevault",
        "mediavault",
        "filevault",
        "galleryvault",
        "videovault",
        "notevault",
    )

    private val PASSWORD_MANAGER_MARKERS = listOf(
        "bitwarden",
        "1password",
        "onepassword",
        "keepass",
        "lastpass",
        "dashlane",
        "nordpass",
        "protonpass",
        "enpass",
        "keyvault",
        "passvault",
        "keepersecurity",
        "roboform",
    )

    private val AUTHENTICATOR_MARKERS = listOf(
        "authenticator",
        "authy",
        "totp",
        "duosecurity",
        "okta.android.auth",
        "aegis",
        "yubico",
    )

    private val WALLET_UPI_MARKERS = listOf(
        "phonepe",
        "paytm",
        "nbu.paisa",
        "gpay",
        "bhim",
        "venmo",
        "cashapp",
        "squareup.cash",
        "revolut",
        "wise",
        "transferwise",
        "paypal",
        "zelle",
        "mercadopago",
        "payzapp",
        "cred.club",
        "mobikwik",
        "freecharge",
    )

    private val CURATED_BANKING_MARKERS = listOf(
        "chase",
        "bofa",
        "bankofamerica",
        "hdfc",
        "icici",
        "sbi",
        "axis",
        "kotak",
        "vaultbank",
        "nubank",
        "monzo",
        "starling",
        "n26",
        "dbs",
        "citi",
        "citibank",
        "citimobile",
        "wellsfargo",
        "capitalone",
        "amex",
        "americanexpress",
        "hsbc",
        "barclays",
        "lloyds",
        "natwest",
        "scotiabank",
        "usbank",
        "pnc",
        "ing.mobile",
    )

    private val GENERIC_BANKING_KEYWORDS = listOf(
        "bank",
        "netbanking",
        "mobilebanking",
    )

    private val GENERIC_WALLET_KEYWORDS = listOf(
        "wallet",
    )

    private val PAYMENT_COMMERCE_TOKENS = listOf(
        "quickpay",
        "checkout",
        "payment",
        "payments",
        "billing",
        "stripe",
        "klarna",
        "afterpay",
        "splitwise",
        "cashier",
        "razorpay",
        "payu",
        "billpay",
    )
}
