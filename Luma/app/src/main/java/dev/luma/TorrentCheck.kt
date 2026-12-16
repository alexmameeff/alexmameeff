package dev.luma

/** Validates the bencode envelope without decoding binary strings into text. */
internal class TorrentCheck private constructor(private val data: ByteArray) {
    private var at = 0
    private var nodes = 0
    private var info = false
    private var name = false
    private var payload = false
    private var hashes = false
    private fun peek() = data[at].toInt().toChar()
    private fun number(end: Char): Long {
        val start = at
        if (end == 'e' && peek() == '-') at++
        val digits = at
        while (peek() in '0'..'9') at++
        require(at > digits && at - start <= 20 && peek() == end)
        return String(data, start, at++ - start, Charsets.US_ASCII).toLong()
    }
    private fun string(key: Boolean = false): String {
        val n = number(':')
        require(n in 0..(data.size - at).toLong())
        val start = at
        at += n.toInt()
        return if (key && n <= 32) String(data, start, n.toInt(), Charsets.US_ASCII) else ""
    }
    private fun value(depth: Int, inInfo: Boolean = false) {
        require(depth <= 48 && ++nodes <= 250000)
        when (peek()) {
            'd' -> {
                at++
                while (peek() != 'e') {
                    val key = string(true)
                    val isInfo = depth == 0 && key == "info"
                    if (isInfo) {
                        require(!info && peek() == 'd')
                        info = true
                    }
                    if (inInfo) when (key) {
                        "name", "name.utf-8" -> name = peek() in '1'..'9'
                        "files" -> payload = peek() == 'l'
                        "length" -> payload = peek() == 'i'
                        "file tree" -> payload = peek() == 'd'
                        "pieces" -> hashes = peek() in '0'..'9'
                        "meta version" -> hashes = peek() == 'i'
                    }
                    value(depth + 1, isInfo)
                }
                at++
            }
            'l' -> {
                at++
                while (peek() != 'e') value(depth + 1)
                at++
            }
            'i' -> { at++; number('e') }
            else -> string()
        }
    }
    companion object {
        fun valid(bytes: ByteArray): Boolean = runCatching {
            val reader = TorrentCheck(bytes)
            reader.value(0)
            reader.at == bytes.size && reader.info && reader.name && reader.payload && reader.hashes
        }.getOrDefault(false)
    }
}