package com.skydive.mobile.core.router

import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

data class WakeMatchResult(
    val matched: Boolean,
    val matchedPhrase: String = "",
    val trailingCommand: String = "",
)

/**
 * Pure-Kotlin wake-word matcher supporting any 1- or 2-word custom assistant name,
 * optional wake prefixes ("hey", "ok", "okay", "hi", "yo", "hello"), phonetic/fuzzy
 * Levenshtein matching, and one-breath trailing command extraction.
 */
object WakeWordMatcher {

    private const val DEFAULT_WAKE_NAME = "Aero"
    private const val DEFAULT_WAKE_TOKEN = "aero"

    private val WAKE_PREFIXES = setOf(
        "hey",
        "ok",
        "okay",
        "hi",
        "yo",
        "hello",
    )

    private val AERO_UNCONDITIONAL_ALIASES = setOf(
        "arrow",
        "airo",
        "erro",
        "euro",
        "ayro",
    )

    private val AERO_PREFIX_ONLY_ALIASES = setOf(
        "hero",
    )

    private val WORD_TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val LEADING_PLEASE_REGEX = Regex("^please(?=\\s|[\\p{P}]|$)", RegexOption.IGNORE_CASE)

    private data class WordToken(
        val raw: String,
        val norm: String,
        val start: Int,
        val endExclusive: Int,
    )

    fun match(transcript: String, customWakeName: String): WakeMatchResult {
        if (transcript.isBlank()) return WakeMatchResult(matched = false)

        val wakeTokens = tokenize(customWakeName)
        if (wakeTokens.isEmpty()) return WakeMatchResult(matched = false)

        val spokenTokens = tokenize(transcript)
        if (spokenTokens.isEmpty()) return WakeMatchResult(matched = false)

        val wakeNorms = wakeTokens.map { it.norm }

        // 1. Try matching with a leading wake prefix (e.g. "hey", "ok", "okay", "hi", "yo", "hello")
        //    or spoken two-token "o k" before the wake name.
        val prefixLength = leadingPrefixTokenCount(spokenTokens)
        if (prefixLength > 0 && spokenTokens.size > prefixLength) {
            val matchedEnd = matchWakeTokensAt(
                spoken = spokenTokens,
                startIndex = prefixLength,
                wakeNorms = wakeNorms,
                hasLeadingPrefix = true,
            )
            if (matchedEnd != null) {
                return buildMatchResult(transcript, spokenTokens, matchedEnd)
            }
        }

        // 2. Try matching the bare wake name directly at the start of the utterance.
        val bareEnd = matchWakeTokensAt(
            spoken = spokenTokens,
            startIndex = 0,
            wakeNorms = wakeNorms,
            hasLeadingPrefix = false,
        )
        if (bareEnd != null) {
            return buildMatchResult(transcript, spokenTokens, bareEnd)
        }

        return WakeMatchResult(matched = false)
    }

    fun displayTriggerPhrase(customWakeName: String): String {
        val cleaned = customWakeName
            .trim()
            .replace(MULTI_SPACE_REGEX, " ")
        if (cleaned.isEmpty()) return "Hey $DEFAULT_WAKE_NAME"

        val firstToken = tokenize(cleaned).firstOrNull()?.norm.orEmpty()
        return if (firstToken in WAKE_PREFIXES) {
            cleaned
        } else {
            "Hey $cleaned"
        }
    }

    private fun leadingPrefixTokenCount(spoken: List<WordToken>): Int {
        if (spoken.isEmpty()) return 0
        if (spoken[0].norm in WAKE_PREFIXES) return 1
        if (spoken.size >= 2 && spoken[0].norm == "o" && spoken[1].norm == "k") return 2
        return 0
    }

    /**
     * Attempts to match [wakeNorms] starting at [startIndex] in [spoken].
     * Returns the exclusive end token index on match, or null otherwise.
     */
    private fun matchWakeTokensAt(
        spoken: List<WordToken>,
        startIndex: Int,
        wakeNorms: List<String>,
        hasLeadingPrefix: Boolean,
    ): Int? {
        if (startIndex >= spoken.size) return null

        // Standard token-by-token match (1-word or multi-word wake name).
        if (startIndex + wakeNorms.size <= spoken.size) {
            var allMatched = true
            for (i in wakeNorms.indices) {
                val candidate = spoken[startIndex + i].norm
                val target = wakeNorms[i]
                val precedingIsPrefix = hasLeadingPrefix ||
                    (i > 0 && wakeNorms[i - 1] in WAKE_PREFIXES)
                if (!tokenMatches(candidate, target, precedingIsPrefix)) {
                    allMatched = false
                    break
                }
            }
            if (allMatched) {
                return startIndex + wakeNorms.size
            }
        }

        // Handle STT concatenating a 2-word custom wake name into a single token (e.g. "Ironman" for "Iron Man").
        if (wakeNorms.size == 2 && wakeNorms[0] !in WAKE_PREFIXES) {
            val joinedWake = wakeNorms[0] + wakeNorms[1]
            val candidate = spoken[startIndex].norm
            if (tokenMatches(candidate, joinedWake, hasLeadingPrefix)) {
                return startIndex + 1
            }
        }

        return null
    }

    private fun tokenMatches(
        candidate: String,
        target: String,
        hasWakePrefix: Boolean,
    ): Boolean {
        if (candidate == target) return true

        // Allow "ok" <-> "okay" equivalence when part of a custom wake name.
        if ((target == "ok" && candidate == "okay") || (target == "okay" && candidate == "ok")) {
            return true
        }

        if (target == DEFAULT_WAKE_TOKEN) {
            if (candidate in AERO_UNCONDITIONAL_ALIASES) return true
            if (candidate in AERO_PREFIX_ONLY_ALIASES) return hasWakePrefix
        }

        val maxDistance = when {
            target.length <= 3 -> 0
            target.length <= 5 -> 1
            else -> 2
        }
        if (maxDistance == 0) return false
        if (abs(candidate.length - target.length) > maxDistance) return false

        return levenshteinDistance(candidate, target) <= maxDistance
    }

    private fun buildMatchResult(
        transcript: String,
        spokenTokens: List<WordToken>,
        matchedEndExclusive: Int,
    ): WakeMatchResult {
        val phrase = spokenTokens
            .subList(0, matchedEndExclusive)
            .joinToString(" ") { it.raw }
        val lastEndChar = spokenTokens[matchedEndExclusive - 1].endExclusive
        val rawTrailing = if (lastEndChar < transcript.length) {
            transcript.substring(lastEndChar)
        } else {
            ""
        }
        return WakeMatchResult(
            matched = true,
            matchedPhrase = phrase,
            trailingCommand = cleanTrailingCommand(rawTrailing),
        )
    }

    private fun cleanTrailingCommand(raw: String): String {
        var cleaned = raw.trimStart { it.isWhitespace() || isDelimiterPunctuation(it) }
        val pleaseMatch = LEADING_PLEASE_REGEX.find(cleaned)
        if (pleaseMatch != null) {
            cleaned = cleaned
                .substring(pleaseMatch.range.last + 1)
                .trimStart { it.isWhitespace() || isDelimiterPunctuation(it) }
        }
        return cleaned.trim()
    }

    private fun isDelimiterPunctuation(c: Char): Boolean {
        return when (c) {
            ',', '.', ':', ';', '!', '?', '-', '–', '—', '/', '|', '"', '\'', '“', '”', '‘', '’' -> true
            else -> false
        }
    }

    private fun tokenize(input: String): List<WordToken> {
        return WORD_TOKEN_REGEX.findAll(input).map { match ->
            val raw = match.value
            WordToken(
                raw = raw,
                norm = raw.lowercase(Locale.ROOT),
                start = match.range.first,
                endExclusive = match.range.last + 1,
            )
        }.toList()
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(prev[j] + 1, curr[j - 1] + 1),
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
