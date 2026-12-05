package ru.forum.adbfastboottool

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalShellTest {
    private fun newShell(home: File) = LocalShell(
        availableSpace = { Files.getFileStore(it.toPath()).usableSpace },
        initialHome = home,
        shellExecutable = File("/bin/sh"),
    )

    private fun withWorkspace(test: suspend (File) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("nekoflash-local").toFile()
        try { test(root) } finally { root.deleteRecursively() }
    }

    private suspend fun File.runCommand(shell: LocalShell, command: String, output: MutableList<String> = mutableListOf()): LocalShell.Output =
        requireNotNull(shell.execute(
            line = command,
            workspace = { this },
            onShellOutput = output::add,
            confirmOverwrite = { false },
        ))

    @Test fun helpAndClearAreTheOnlyBuiltInTerminalResponses() {
        val root = Files.createTempDirectory("nekoflash-help").toFile()
        try {
            val shell = newShell(root)
            val help = listOf("Android host terminal", "Use adb shell for the connected device.")
            assertEquals(help, shell.quickOutput("help", help)?.lines)
            assertEquals(help, shell.quickOutput("", help)?.lines)
            assertTrue(requireNotNull(shell.quickOutput("clear")).clearTerminal)
            assertNull(shell.quickOutput("ls", help))
            assertNull(shell.quickOutput("toybox ls", help))
            assertNull(shell.quickOutput("printf ready", help))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun systemShellAndExternalHostBinariesRunWithoutAnOptInFlag() = withWorkspace { home ->
        val shell = newShell(home)
        val output = mutableListOf<String>()
        val result = home.runCommand(shell, "/bin/ls -1 /", output)
        assertEquals(0, result.exitCode)
        assertTrue(result.streamedOutput)
        assertTrue(output.isNotEmpty())

        output.clear()
        val environment = home.runCommand(
            shell,
            "printf '%s\\n%s\\n%s' \"\$HOME\" \"\$PWD\" \"\$SHELL\"",
            output,
        )
        assertEquals(0, environment.exitCode)
        assertEquals(listOf(home.absolutePath, home.absolutePath, "/bin/sh"), output)
        assertFalse(File(home, "bin/su").exists())
        assertFalse(File(home, "bin/run-as").exists())
    }

    @Test fun workingDirectoryPersistsBetweenCommands() = withWorkspace { home ->
        val child = File(home, "ROM files").apply { mkdir() }
        val shell = newShell(home)

        assertEquals(0, home.runCommand(shell, "cd 'ROM files'").exitCode)
        assertEquals("~/ROM files", shell.prompt())

        val output = mutableListOf<String>()
        val pwd = home.runCommand(shell, "pwd", output)
        assertEquals(0, pwd.exitCode)
        assertEquals(listOf(child.canonicalPath), output)
        assertEquals(child.canonicalFile, shell.workingDirectory?.canonicalFile)

        assertEquals(0, home.runCommand(shell, "cd -").exitCode)
        assertEquals("~", shell.prompt())
    }

    @Test fun nativePipelinesAndRedirectionsUseTheAndroidHostShell() = withWorkspace { home ->
        val shell = newShell(home)
        val output = mutableListOf<String>()
        val create = home.runCommand(shell, "printf 'alpha\\nbeta\\n' > sample.txt")
        assertEquals(0, create.exitCode)
        assertEquals("alpha\nbeta\n", File(home, "sample.txt").readText())

        val pipeline = home.runCommand(shell, "/bin/cat sample.txt | /bin/grep beta", output)
        assertEquals(0, pipeline.exitCode)
        assertEquals(listOf("beta"), output)
    }

    @Test fun standardExportIsARegularShellBuiltin() = withWorkspace { home ->
        val output = mutableListOf<String>()
        val result = home.runCommand(
            newShell(home),
            "export NEKO_TEST_VALUE=ready; printf '%s' \"\$NEKO_TEST_VALUE\"",
            output,
        )
        assertEquals(0, result.exitCode)
        assertEquals(listOf("ready"), output)
    }

    @Test fun bashCompatibilityWrapperRunsScriptsWithoutConfiguration() = withWorkspace { home ->
        val script = File(home, "check.sh").apply {
            writeText("printf 'SCRIPT_OK:%s:%s\\n' \"\$PWD\" \"\$1\"\n")
        }
        val output = mutableListOf<String>()
        val result = home.runCommand(newShell(home), "bash check.sh argument", output)
        assertEquals(0, result.exitCode)
        assertEquals(listOf("SCRIPT_OK:${home.absolutePath}:argument"), output)
    }

    @Test fun explicitLocalFilesystemCommandsKeepManagedWorkspaceState() = withWorkspace { home ->
        val folder = File(home, "workspace").apply { mkdir() }
        val source = File(home, "source.img").apply { writeText("fixture") }
        val copy = File(folder, "copy.img")
        val shell = newShell(home)

        assertEquals(0, home.runCommand(shell, "local cd workspace").exitCode)
        assertEquals(folder.canonicalFile, shell.workingDirectory?.canonicalFile)

        val pwd = home.runCommand(shell, "local pwd")
        assertEquals(listOf(folder.path), pwd.lines)

        assertEquals(0, home.runCommand(shell, "local cp ../source.img copy.img").exitCode)
        assertEquals("fixture", copy.readText())
    }

    @Test fun explicitLocalPrefixExecutesOnTheHostAndIsNotRequiredByDefault() = withWorkspace { home ->
        val shell = newShell(home)
        val output = mutableListOf<String>()
        val result = home.runCommand(shell, "local printf 'HOST_OK'", output)
        assertEquals(0, result.exitCode)
        assertEquals(listOf("HOST_OK"), output)
        assertTrue(shell.requiresWorkspace("toybox ls"))
        assertFalse(shell.requiresWorkspace("help"))
        assertFalse(shell.requiresWorkspace("clear"))
    }

    @Test fun processExitCodesAndCancellationArePreserved() = withWorkspace { home ->
        val shell = newShell(home)
        assertEquals(1, home.runCommand(shell, "/bin/false").exitCode)

        val cancellation = ImportCancellation().apply { cancel() }
        val error = runCatching {
            shell.execute(
                line = "printf never",
                workspace = { home },
                cancellation = cancellation,
                confirmOverwrite = { false },
            )
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test fun sharedWorkspaceRemainsAvailableUnderHomeDownload() = withWorkspace { root ->
        val home = File(root, "HOME")
        val workspace = File(root, "Download/NekoFlash").apply { mkdirs() }
        newShell(home).configureHome(home, workspace)

        val link = File(home, "Download/NekoFlash").toPath()
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(workspace.canonicalFile.toPath(), link.toRealPath())
    }
}
