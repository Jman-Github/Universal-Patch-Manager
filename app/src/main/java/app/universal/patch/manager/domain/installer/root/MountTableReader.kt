package app.universal.patch.manager.domain.installer.root

data class MountInfoEntry(
    val mountId: Int,
    val parentId: Int,
    val root: String,
    val mountPoint: String,
    val options: Set<String>,
    val fileSystem: String,
    val source: String,
    val superOptions: Set<String>
)

class MountTableReader(private val shell: RootShellGateway? = null) {
    suspend fun read(): List<MountInfoEntry> {
        val gateway = requireNotNull(shell) { "A shell gateway is required to read mountinfo" }
        return inspectRootState {
            val result = gateway.runIsolatedBounded(
                "cat /proc/self/mountinfo",
                READ_TIMEOUT_SECONDS,
                "root mount table read"
            ).requireSuccess("Read mount table")
            check(result.stderr.none(String::isNotBlank)) { "Mount table read reported errors" }
            // Dropping even one damaged row can hide a foreign layer or an owned bind.
            val ids = hashSetOf<Int>()
            val entries = result.stdout.mapIndexed { index, line ->
                val entry = checkNotNull(parseLine(line, strict = true)) { "Invalid mountinfo row ${index + 1}" }
                check(ids.add(entry.mountId)) { "Duplicate mount ID in mountinfo" }
                entry
            }
            check(entries.any { it.mountPoint == "/" }) { "Missing namespace root in mountinfo" }
            entries
        }
    }

    suspend fun mountsAt(paths: Set<String>): List<MountInfoEntry> =
        read().filter { it.mountPoint in paths }

    fun parse(lines: Iterable<String>): List<MountInfoEntry> = lines.mapNotNull(::parseLine)

    fun parseLine(line: String): MountInfoEntry? = parseLine(line, strict = false)

    private fun parseLine(line: String, strict: Boolean): MountInfoEntry? {
        val fields = (if (strict) line else line.trim()).split(' ')
        val separator = fields.indexOf("-")
        if (separator < 6 || fields.size <= separator + 3) return null
        if (strict) {
            if (fields.size != separator + 4 || fields.any(String::isEmpty)) return null
            if (!ID.matches(fields[0]) || !ID.matches(fields[1]) || !DEVICE.matches(fields[2])) return null
            if (!fields[3].startsWith('/') || !fields[4].startsWith('/')) return null
            if (!OPTIONS.matches(fields[5]) || !OPTIONS.matches(fields.last())) return null
            if (line.any { it == '\t' || it == '\r' || it == '\n' || it == '\u0000' }) return null
        }
        return runCatching {
            MountInfoEntry(
                mountId = fields[0].toInt(),
                parentId = fields[1].toInt(),
                root = unescape(fields[3]),
                mountPoint = unescape(fields[4]),
                options = fields[5].split(',').filter(String::isNotBlank).toSet(),
                fileSystem = fields[separator + 1],
                source = unescape(fields[separator + 2]),
                superOptions = fields[separator + 3].split(',').filter(String::isNotBlank).toSet()
            )
        }.getOrNull()
    }

    companion object {
        private const val READ_TIMEOUT_SECONDS = 15L
        private val ID = Regex("[0-9]+")
        private val DEVICE = Regex("[0-9]+:[0-9]+")
        private val OPTIONS = Regex("r[ow](,.*)?")

        fun unescape(value: String): String = value.replace(Regex("\\\\([0-7]{3})")) { match ->
            match.groupValues[1].toInt(8).toChar().toString()
        }
    }
}
