package app.onritsu.android.data

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Lyrics files come in whatever encoding their author used. */
object LyricsText {
    /** Null when the text cannot be read, which is better than showing garbage. */
    fun decode(bytes: ByteArray, language: String = Locale.getDefault().language): String? {
        val text = when {
            bytes.startsWith(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            bytes.startsWith(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bytes.startsWith(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> decodeUtf8(bytes) ?: decodeLegacy(bytes, language) ?: return null
        }
        return text.replace("\r\n", "\n").replace('\r', '\n')
    }

    fun decodeStrict(bytes: ByteArray, charset: Charset): String? =
        try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    /** A few damaged characters do not make a UTF-8 file something else. */
    private fun decodeUtf8(bytes: ByteArray): String? {
        val text = String(bytes, Charsets.UTF_8)
        val broken = text.count { it == '\uFFFD' }
        return text.takeIf { broken * 2 <= text.count { it.code >= 0x80 } }
    }

    private fun decodeLegacy(bytes: ByteArray, language: String): String? {
        // Kana gives Japanese away whatever the phone's language is.
        val japanese = charsetOrNull("windows-31j")?.let { decodeStrict(bytes, it) }
        if (japanese != null && (language == "ja" || isMostlyJapanese(japanese))) return japanese
        val names = when (language) {
            "ko" -> listOf("x-windows-949", "EUC-KR")
            "zh" -> listOf("GB18030", "Big5")
            "cs", "sk", "pl", "hu", "sl", "hr", "bs", "ro", "sq" -> listOf("windows-1250")
            "ru", "uk", "be", "bg", "sr", "mk" -> listOf("windows-1251")
            "el" -> listOf("windows-1253")
            "tr" -> listOf("windows-1254")
            else -> emptyList()
        }
        for (name in names) {
            charsetOrNull(name)?.let { decodeStrict(bytes, it) }?.let { return it }
        }
        val western = if (isCentralEuropean(bytes)) "windows-1250" else "windows-1252"
        val text = String(bytes, charsetOrNull(western) ?: Charsets.ISO_8859_1)
        val foreign = bytes.count { it < 0 } > bytes.count { isAsciiLetter(it.toInt()) } ||
            text.any { it in '\u0080'..'\u009F' || it == '\uFFFD' }
        return text.takeIf { !foreign }
    }

    /** Looks for letters that windows-1250 has where windows-1252 has signs nobody writes there. */
    private fun isCentralEuropean(bytes: ByteArray): Boolean = bytes.indices.any { i ->
        val before = if (i > 0) bytes[i - 1].toInt() and 0xFF else 0
        val afterLetter = isAsciiLetter(before) || before >= 0xC0
        val beforeVowel = i + 1 < bytes.size && bytes[i + 1].toInt().toChar() in "aeiouAEIOU"
        when (bytes[i].toInt() and 0xFF) {
            0x8A, in 0x8D..0x8F, 0x9A, 0x9D, 0x9E -> true
            0xB3, 0xB9, 0xBC, 0xBE, 0xBF -> afterLetter
            0xC8, 0xE8 -> beforeVowel
            else -> false
        }
    }

    private fun isAsciiLetter(code: Int) = code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code

    private fun isMostlyJapanese(text: String): Boolean {
        val foreign = text.count { it.code >= 0x80 }
        val kana = text.count { it in '\u3041'..'\u30FF' }
        return kana > 0 && kana * 5 >= foreign
    }

    private fun charsetOrNull(name: String): Charset? = runCatching { Charset.forName(name) }.getOrNull()

    private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it].toByte() }
}
