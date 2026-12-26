package com.linkvault.app.capture

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Pure URL extraction and validation for text received by the Android share surface. */
object CaptureInput {
    const val MAX_URL_LENGTH = 4096
    const val MAX_INPUT_LENGTH = 20_000

    private val urlPattern = Regex(
        pattern = """(?i)(?<![a-z0-9_/+\-])https?://[^\s<>\"“”]+""",
    )

    fun parse(text: String): ParseResult {
        if (text.length > MAX_INPUT_LENGTH) {
            return ParseResult(inputTooLong = true)
        }

        val urls = linkedSetOf<String>()
        val rejected = mutableListOf<RejectedCandidate>()

        urlPattern.findAll(text).forEach { match ->
            val candidate = trimSharedTextPunctuation(match.value)
            if (candidate.isEmpty()) return@forEach

            when (val validation = validate(candidate)) {
                is UrlValidation.Valid -> urls += validation.url
                is UrlValidation.Invalid -> rejected += RejectedCandidate(candidate, validation.reason)
            }
        }

        return ParseResult(urls = urls.toList(), rejected = rejected)
    }

    fun validate(value: String): UrlValidation {
        val candidate = value.trim()
        if (candidate.length > MAX_URL_LENGTH) {
            return UrlValidation.Invalid(InvalidUrlReason.TOO_LONG)
        }
        return webUrlIssue(candidate)?.let { UrlValidation.Invalid(it) } ?: UrlValidation.Valid(candidate)
    }

    /** Accepts what the server's WHATWG parser accepts; java.net.URI rejects `|`, `^` and IDN hosts. */
    internal fun webUrlIssue(url: String): InvalidUrlReason? {
        if (url.isEmpty() || url.any(Char::isWhitespace) || '\\' in url) {
            return InvalidUrlReason.MALFORMED
        }
        if (
            !url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return InvalidUrlReason.UNSUPPORTED_SCHEME
        }
        val authority = url.substringAfter("://").takeWhile { it !in "/?#" }
        return when {
            '@' in authority -> InvalidUrlReason.USER_INFO_NOT_ALLOWED
            authority.isEmpty() || authority.startsWith(':') -> InvalidUrlReason.HOST_REQUIRED
            url.toHttpUrlOrNull() == null -> InvalidUrlReason.MALFORMED
            else -> null
        }
    }

    private fun trimSharedTextPunctuation(value: String): String {
        var candidate = value
        while (candidate.isNotEmpty()) {
            val last = candidate.last()
            val shouldTrim = when (last) {
                '.', ',', ';', ':', '!', '?',
                '。', '，', '、', '；', '：', '！', '？', '…',
                '\'', '’', '}', '>' -> true
                ')' -> candidate.count { it == ')' } > candidate.count { it == '(' }
                ']' -> candidate.count { it == ']' } > candidate.count { it == '[' }
                else -> false
            }
            if (!shouldTrim) break
            candidate = candidate.dropLast(1)
        }
        return candidate
    }
}

data class ParseResult(
    val urls: List<String> = emptyList(),
    val rejected: List<RejectedCandidate> = emptyList(),
    val inputTooLong: Boolean = false,
)

data class RejectedCandidate(
    val candidate: String,
    val reason: InvalidUrlReason,
)

sealed interface UrlValidation {
    data class Valid(val url: String) : UrlValidation

    data class Invalid(val reason: InvalidUrlReason) : UrlValidation
}

enum class InvalidUrlReason {
    TOO_LONG,
    MALFORMED,
    UNSUPPORTED_SCHEME,
    USER_INFO_NOT_ALLOWED,
    HOST_REQUIRED,
}
