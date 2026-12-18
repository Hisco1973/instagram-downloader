package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType

enum class MediaKind { PHOTO, VIDEO }

data class MediaItem(
    val url: String,
    val kind: MediaKind
)

data class ExtractedContent(
    val media: List<MediaItem>,
    val caption: String,
    val author: String,
    val postedAt: String,
    val likes: Long,
    val contentType: ContentType
)

open class ExtractionException(message: String) : Exception(message)
class NeedsLoginException(message: String) : ExtractionException(message)
class PrivateContentException(message: String) : ExtractionException(message)
class RateLimitException(message: String) : ExtractionException(message)

object JsonUtil {
    /** Decodifica le sequenze di escape tipiche dei JSON inline nelle pagine HTML. */
    fun unescape(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }                    '/' -> { sb.append('/'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '\'' -> { sb.append('\''); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val hex = raw.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                            } else {
                                sb.append(c); i++
                            }
                        } else {
                            sb.append(c); i++
                        }
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
