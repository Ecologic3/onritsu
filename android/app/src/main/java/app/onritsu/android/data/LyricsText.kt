package app.onritsu.android.data

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Lyrics files come in whatever encoding their author used. */
object LyricsText {
    fun decode(bytes: ByteArray, language: String = Locale.getDefault().language): String {
        val text = when {
            bytes.startsWith(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            bytes.startsWith(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bytes.startsWith(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> decodeStrict(bytes, Charsets.UTF_8) ?: decodeLegacy(bytes, language)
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

    private fun decodeLegacy(bytes: ByteArray, language: String): String {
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
        return String(bytes, charsetOrNull("windows-1252") ?: Charsets.ISO_8859_1)
    }

    private fun isMostlyJapanese(text: String): Boolean {
        val foreign = text.count { it.code >= 0x80 }
        val kana = text.count { it in '\u3041'..'\u30FF' }
        return kana > 0 && kana * 5 >= foreign
    }

    private fun charsetOrNull(name: String): Charset? = runCatching { Charset.forName(name) }.getOrNull()

    private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it].toByte() }
}
