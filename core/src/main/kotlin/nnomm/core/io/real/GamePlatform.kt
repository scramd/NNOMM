package nnomm.core.io.real

import java.nio.file.*
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.*
import nnomm.core.model.GamePlatform

internal const val WINDOWS_GAME_EXE = "NuclearOption.exe"
internal const val LINUX_GAME_EXE = "NuclearOption.x86_64"

internal const val BEPINEX_WIN_X64_URL =
    "https://github.com/BepInEx/BepInEx/releases/download/v5.4.23.4/BepInEx_win_x64_5.4.23.4.zip"
internal const val BEPINEX_WIN_X64_SHA256 =
    "f881201b79da03e513bf97cdf39607ffa7f9e0d31a519b1aeeca8eb60f8309e7"

internal const val BEPINEX_LINUX_X64_URL =
    "https://github.com/BepInEx/BepInEx/releases/download/v5.4.23.4/BepInEx_linux_x64_5.4.23.4.zip"
internal const val BEPINEX_LINUX_X64_SHA256 =
    "2722c37c69251e1fe8d25707c8ecf41d9b8c92d8311c6832aa4777c9db9ac0f6"

/**
 * Detects whether [folder] holds a Windows/Proton build (`NuclearOption.exe`) or a native Linux
 * build (`NuclearOption.x86_64`). Rejects symbolic links via [safe].
 */
fun detectGameExecutable(
    folder: Path,
    osName: String = System.getProperty("os.name"),
): Pair<String, GamePlatform>? {
    if (!folder.isDirectory()) return null
    val hasWin =
        runCatching { safe(folder, WINDOWS_GAME_EXE).isRegularFile() }.getOrDefault(false)
    val hasLinux =
        runCatching { safe(folder, LINUX_GAME_EXE).isRegularFile() }.getOrDefault(false)
    return when {
        hasWin && !hasLinux -> WINDOWS_GAME_EXE to GamePlatform.WINDOWS
        hasLinux && !hasWin -> LINUX_GAME_EXE to GamePlatform.LINUX_NATIVE
        hasWin && hasLinux -> {
            val winTime =
                runCatching { Files.getLastModifiedTime(folder.resolve(WINDOWS_GAME_EXE)) }
                    .getOrNull()
            val linuxTime =
                runCatching { Files.getLastModifiedTime(folder.resolve(LINUX_GAME_EXE)) }
                    .getOrNull()
            when {
                winTime != null && linuxTime != null && linuxTime > winTime ->
                    LINUX_GAME_EXE to GamePlatform.LINUX_NATIVE
                winTime != null && linuxTime != null && winTime > linuxTime ->
                    WINDOWS_GAME_EXE to GamePlatform.WINDOWS
                osName.startsWith("Linux", true) -> LINUX_GAME_EXE to GamePlatform.LINUX_NATIVE
                else -> WINDOWS_GAME_EXE to GamePlatform.WINDOWS
            }
        }
        else -> null
    }
}

fun hasGameExecutable(folder: Path): Boolean = detectGameExecutable(folder) != null

internal fun loaderConfigName(platform: GamePlatform): String =
    if (platform == GamePlatform.LINUX_NATIVE) "run_bepinex.sh" else "doorstop_config.ini"

internal fun ensureExecutable(path: Path) {
    if (!path.isRegularFile()) return
    val view =
        runCatching { Files.getFileAttributeView(path, PosixFileAttributeView::class.java) }
            .getOrNull() ?: return
    runCatching {
        val perms = view.readAttributes().permissions().toMutableSet()
        perms += PosixFilePermission.OWNER_EXECUTE
        if (PosixFilePermission.GROUP_READ in perms) perms += PosixFilePermission.GROUP_EXECUTE
        if (PosixFilePermission.OTHERS_READ in perms) perms += PosixFilePermission.OTHERS_EXECUTE
        Files.setPosixFilePermissions(path, perms)
    }
}

/**
 * Byte-preserving editor for BepInEx's Linux `run_bepinex.sh` Doorstop settings (`enabled="1"` /
 * `enabled="0"`).
 */
internal object RunBepInExScript {
    val charset = Charsets.ISO_8859_1
    private val enabledRegex = Regex("""^(\s*enabled\s*=\s*)(["']?)([^"'\s#]*)(["']?)(.*)$""")
    private val targetRegex = Regex("""^\s*target_assembly\s*=\s*(["']?)([^"'\s#]+)\1.*$""")

    class Document internal constructor(bytes: ByteArray) {
        private val lines = split(String(bytes, charset))
        private val newline
            get() = lines.firstOrNull { it.end.isNotEmpty() }?.end ?: "\n"

        private fun enabledIndex(): Int? =
            lines.indices.firstOrNull { line ->
                val trimmed = lines[line].text.trimStart()
                !trimmed.startsWith('#') && enabledRegex.matches(lines[line].text)
            }

        private fun targetValue(): String? =
            lines.firstNotNullOfOrNull { line ->
                val trimmed = line.text.trimStart()
                if (trimmed.startsWith('#')) null
                else targetRegex.matchEntire(line.text)?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }
            }

        val healthy: Boolean
            get() = enabledIndex() != null && targetValue() != null

        val explicitlyDisabled: Boolean
            get() {
                val at = enabledIndex() ?: return false
                val v = enabledRegex.matchEntire(lines[at].text)?.groupValues?.get(3) ?: return false
                return v == "0" || v.equals("false", true)
            }

        fun setEnabled(value: Boolean): ByteArray {
            val flag = if (value) "1" else "0"
            val at = enabledIndex()
            if (at != null) {
                val match = enabledRegex.matchEntire(lines[at].text)!!
                val prefix = match.groupValues[1]
                val openQuote = match.groupValues[2]
                val closeQuote = match.groupValues[4]
                val suffix = match.groupValues[5]
                lines[at].text =
                    if (openQuote.isNotEmpty() && openQuote == closeQuote)
                        "$prefix$openQuote$flag$closeQuote$suffix"
                    else "$prefix\"$flag\"$suffix"
            } else {
                val insertAt = if (lines.firstOrNull()?.text?.startsWith("#!") == true) 1 else 0
                lines.add(insertAt, Line("enabled=\"$flag\"", newline))
            }
            return bytes()
        }

        fun bytes(): ByteArray = lines.joinToString("") { it.text + it.end }.toByteArray(charset)
    }

    private data class Line(var text: String, var end: String)

    private fun split(text: String): MutableList<Line> {
        val lines = mutableListOf<Line>()
        var start = 0
        var at = 0
        while (at < text.length) {
            if (text[at] != '\r' && text[at] != '\n') {
                at++
                continue
            }
            val end = if (text[at] == '\r' && text.getOrNull(at + 1) == '\n') at + 2 else at + 1
            lines += Line(text.substring(start, at), text.substring(at, end))
            at = end
            start = at
        }
        if (start < text.length) lines += Line(text.substring(start), "")
        return lines
    }

    fun read(bytes: ByteArray) = Document(bytes)
}
