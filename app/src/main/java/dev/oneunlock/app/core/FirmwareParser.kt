package dev.oneunlock.app.core

data class FirmwareInfo(
    val pda: String,
    val modelCode: String,
    val region: String,
    val updateType: Char,
    val binary: Int,
    val majorGeneration: Char,
    val year: Char,
    val month: Char,
    val revision: Char
) {
    val binaryLabel: String
        get() = if (binary <= 9) binary.toString() else ('A' + (binary - 10)).toString()
    val yearValue: Int get() = 2001 + (year - 'A')
    val monthValue: Int get() = 1 + (month - 'A')
}

object FirmwareParser {
    private const val BINARY_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val MONTHS = "ABCDEFGHIJKL"

    // Samsung PDA format: <model><region:2><update:U|S><binary:1-9A-Z><generation><year><month:A-L><revision>
    fun parse(build: String, model: String): FirmwareInfo? {
        val code = model.removePrefix("SM-").trim().uppercase()
        if (code.isEmpty()) return null
        val b = build.trim().uppercase()
        if (b.isEmpty()) return null
        var idx = b.indexOf(code)
        while (idx >= 0) {
            val end = idx + code.length + 8
            val boundaryStart = idx == 0 || !b[idx - 1].isLetterOrDigit()
            val boundaryEnd = end <= b.length && (end == b.length || !b[end].isLetterOrDigit())
            if (boundaryStart && boundaryEnd) {
                val pda = b.substring(idx, end)
                val rest = pda.substring(code.length)
                val region = rest.substring(0, 2)
                val update = rest[2]
                val binaryChar = rest[3]
                val major = rest[4]
                val year = rest[5]
                val month = rest[6]
                val revision = rest[7]
                val binary = BINARY_CHARS.indexOf(binaryChar)
                if (region.all { it.isLetterOrDigit() } &&
                    update.isLetter() &&
                    binary > 0 &&
                    major in 'A'..'Z' &&
                    year in 'A'..'Z' &&
                    month in MONTHS &&
                    (revision.isDigit() || revision in 'A'..'Z')
                ) {
                    return FirmwareInfo(pda, code, region, update, binary, major, year, month, revision)
                }
            }
            idx = b.indexOf(code, idx + 1)
        }
        return null
    }
}
