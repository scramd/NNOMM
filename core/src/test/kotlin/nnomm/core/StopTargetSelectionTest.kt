package nnomm.core

import kotlin.test.*
import nnomm.core.io.real.isGameToStop

/** Which processes Stop may end. The process data is invented; no real process is read or ended. */
class StopTargetSelectionTest {
    private fun assertStops(command: String?, vararg arguments: String) =
        assertTrue(isGameToStop(command, arguments.asList()), "$command ${arguments.asList()}")

    private fun assertSpares(command: String?, vararg arguments: String) =
        assertFalse(isGameToStop(command, arguments.asList()), "$command ${arguments.asList()}")

    @Test
    fun stopsTheGameExecutable() {
        assertStops("""C:\Steam\steamapps\common\Nuclear Option\NuclearOption.exe""")
        assertStops("""C:\Games\NUCLEAROPTION.EXE""", "-windowed")
        assertStops("/home/player/Nuclear Option/NuclearOption.x86_64", "-windowed")
        assertStops("/home/player/Nuclear Option/NuclearOption")
        assertStops("NuclearOption.exe")
    }

    @Test
    fun stopsWineOnlyWhenItRunsTheGame() {
        assertStops("/usr/bin/wine", "/games/Nuclear Option/NuclearOption.exe", "-windowed")
        assertStops("/proton/files/bin/wine64-preloader", """Z:\games\nuclearoption.exe""")

        assertSpares("/usr/bin/wine", "/games/Editor.exe", "/games/NuclearOption.exe")
        assertSpares("/usr/bin/wine", "/games/NuclearOption.exe.bak")
        assertSpares("/usr/bin/wine", "/games/NuclearOption.exe/Other.exe")
        assertSpares("/usr/bin/wineserver")
    }

    @Test
    fun sparesOtherProgramsThatNameTheGame() {
        assertSpares("""C:\Windows\notepad.exe""", """C:\Games\NuclearOption.exe""")
        assertSpares("""C:\Tools\dnSpy.exe""", "NuclearOption.exe")
        assertSpares("/usr/bin/vim", "/games/NuclearOption.x86_64")
        assertSpares("/usr/bin/python3", "/proton/proton", "run", "/games/NuclearOption.exe")
        assertSpares("""C:\Games\NuclearOption.exe\Tool.exe""")
        assertSpares("""C:\Games\NuclearOptionServer.exe""")
        assertSpares("/games/nuclearoption.x86_64") // Linux file names are case-sensitive.
    }

    @Test
    fun sparesProcessesWithMissingData() {
        // The system hides the command or the arguments of processes of other users.
        assertFalse(isGameToStop(null, null))
        assertSpares(null, "/games/NuclearOption.exe")
        assertSpares("", "/games/NuclearOption.exe")
        assertSpares("/usr/bin/wine")
        assertFalse(isGameToStop("/usr/bin/wine", null))
        // The executable alone is enough. Windows never gives the arguments.
        assertTrue(isGameToStop("""C:\Games\NuclearOption.exe""", null))
    }
}
