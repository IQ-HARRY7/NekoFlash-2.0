package ru.forum.adbfastboottool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalWelcomeMessageTest {
    private fun details() = TerminalWelcomeMessage.Details(
        title = "Welcome to NekoFlash-2.0",
        subtitle = "HOST + DEVICE TERMINAL",
        environment = "ENVIRONMENT",
        hostLabel = "HOST", host = "Android 16 · API 36",
        abiLabel = "ABI", abi = "arm64-v8a",
        workspaceLabel = "HOME", workspace = "Private HOME + public shared link",
        shellLabel = "SYSTEM SHELL", shellStatus = "ENABLED · DEFAULT",
        timeLabel = "TIME", time = "21:56",
        dateLabel = "DATE", date = "22 Nov 2026",
        commandSource = "COMMAND ROUTING",
        hostRoute = "HOST = Android /system/bin/sh",
        adbRoute = "ADB = adb shell <command>",
        fastbootRoute = "FASTBOOT = fastboot <command>",
        localAlias = "local <command> = force host routing",
        mixedFastboot = "FASTBOOT chain = authenticated bridge",
        systemShell = "Commands run with the app UID",
        shellExecutable = "SHELL = /system/bin/sh",
        shellPath = "PATH = Android system directories",
        accessLabel = "ACCESS", access = "App UID; not root",
        help = "QUICK HELP", helpHint = "For syntax and examples, execute:",
        transport = "Interactive ADB shell stays on device; local forces host",
    )

    @Test fun everyWelcomeRowFitsTheFixedTerminalWidth() {
        val lines = TerminalWelcomeMessage.layout(details())
        assertEquals(32, lines.size)
        assertTrue(lines.all { TerminalWelcomeMessage.displayWidth(it) == 48 })
    }

    @Test fun welcomeTitleAndHelpAreProminentWithoutListingEveryCommand() {
        val lines = TerminalWelcomeMessage.layout(details())
        assertTrue(lines[1].contains("Welcome to NekoFlash-2.0"))
        assertTrue(lines.any { it.contains("help") })
        assertTrue(lines.any { it.contains("HOST = Android /system/bin/sh") })
        assertTrue(lines.any { it.contains("ADB = adb shell") })
        assertTrue(lines.any { it.contains("FASTBOOT = fastboot") })
        assertTrue(lines.any { it.contains("authenticated bridge") })
        assertTrue(lines.any { it.contains("Android 16 · API 36") })
        assertTrue(lines.any { it.contains("arm64-v8a") })
        assertTrue(lines.any { it.contains("Private HOME + public shared link") })
        assertTrue(lines.any { it.contains("TIME = 21:56") })
        assertTrue(lines.any { it.contains("DATE = 22 Nov 2026") })
        assertTrue(lines.any { it.contains("SYSTEM SHELL") && it.contains("ENABLED · DEFAULT") })
        assertTrue(lines.any { it.contains("/system/bin/sh") })
        assertTrue(lines.any { it.contains("Android system directories") })
        assertFalse(lines.any { it.contains("export") || it.contains("NEKO_USE_DEVICE_BINARIES") })
        assertFalse(lines.any { it.contains("local ls") || it.contains("local cat") || it.contains("local grep") })
    }

    @Test fun framedRowsRestoreEmojiAndKeepBordersAligned() {
        val lines = TerminalWelcomeMessage.layout(details())
        val framed = lines.filter { it.startsWith("║ ") }
        assertTrue(framed.isNotEmpty())
        assertTrue(framed.all { it.first() == '║' && it.last() == '║' })
        assertTrue(framed.all { TerminalWelcomeMessage.displayWidth(it) == 48 })
        listOf("✨", "📱", "🧩", "📁", "🟢", "🕒", "📅", "⌂", "↗", "⚙", "↩", "🔗", "▣", "🔐", "💡", "🔄")
            .forEach { emoji -> assertTrue("Missing $emoji", lines.any { it.contains(emoji) }) }
        assertFalse(framed.any { it.contains("@ ") || it.contains("# ") || it.contains("-> ") })
    }

    @Test fun visualRowsAreRecognizedForSemanticColouring() {
        val lines = TerminalWelcomeMessage.layout(details())
        assertTrue(lines.all(TerminalWelcomeMessage::isWelcomeLine))
        assertFalse(TerminalWelcomeMessage.isWelcomeLine("[Local] command completed"))
        assertFalse(TerminalWelcomeMessage.isWelcomeLine("===="))
    }
}
