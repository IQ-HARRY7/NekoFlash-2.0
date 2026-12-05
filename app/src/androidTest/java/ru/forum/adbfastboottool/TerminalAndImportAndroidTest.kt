package ru.forum.adbfastboottool

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.app.LocaleManager
import android.content.Context
import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.text.Spannable
import android.text.Selection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.LocaleList
import android.provider.Settings
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.lifecycle.MutableLiveData
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** No USB device: command admission/failure and Binder provider fixtures only. */
@RunWith(AndroidJUnit4::class)
class TerminalAndImportAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver
    private val uri = Uri.parse("content://ru.forum.adbfastboottool.dev.test.images/import")
    private val workspace get() = File(context.filesDir, "rev26-import-fixture")
    private val prefs get() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var previousLanguage: String? = null
    private var previousPlatformLanguage = ""
    private fun vm() = DeviceSessionStore.get(context.applicationContext as Application)

    @Before fun prepare() {
        previousLanguage = prefs.getString("language_tag", null)
        if (Build.VERSION.SDK_INT >= 33) previousPlatformLanguage = context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
        prefs.edit().putString("language_tag", "ru").commit()
        resolver.call(uri, "reset", null, null)
        workspace.mkdirs()
        instrumentation.runOnMainSync { DeviceSessionStore.viewModelStore.clear(); OnboardingGate.complete(); setLocale("ru") }
        File(context.filesDir, "execution-state").deleteRecursively()
    }
    @After fun cleanup() {
        resolver.call(uri, "release", null, null)
        instrumentation.runOnMainSync {
            vm().workspaceImport.cancel()
            setLocale(if (Build.VERSION.SDK_INT >= 33) previousPlatformLanguage else previousLanguage.orEmpty())
        }
        waitUntil { !vm().workspaceImport.isBusy }
        instrumentation.runOnMainSync { DeviceSessionStore.viewModelStore.clear() }
        prefs.edit().putString("language_tag", previousLanguage).commit()
        workspace.deleteRecursively(); File(context.filesDir, "execution-state").deleteRecursively()
    }
    private fun setLocale(tag: String) {
        if (Build.VERSION.SDK_INT >= 33) context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
        else AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }
    private fun waitUntil(stage: String = "REV30 asynchronous state", condition: () -> Boolean) =
        waitUntil({ stage }, condition)

    private fun waitUntil(stage: () -> String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "${stage()} did not settle within 15s" }
            Thread.sleep(20)
        }
        instrumentation.waitForIdleSync()
    }
    private fun waitUi(
        scenario: ActivityScenario<MainActivity>,
        stage: String = "REV30 UI",
        condition: (MainActivity) -> Boolean
    ) = waitUi(scenario, { stage }, condition)

    private fun waitUi(
        scenario: ActivityScenario<MainActivity>,
        stage: () -> String,
        condition: (MainActivity) -> Boolean
    ) = waitUntil(stage) {
        var ready = false; scenario.onActivity { ready = condition(it) }; ready
    }
    private fun expanded(activity: MainActivity) = BottomSheetBehavior.from(activity.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_EXPANDED
    private fun visible(view: View) {
        val rect = Rect()
        assertTrue("Control not visible: ${view.id}", view.getGlobalVisibleRect(rect))
        assertEquals("Clipped width", view.width, rect.width()); assertEquals("Clipped height", view.height, rect.height())
    }
    private fun field(activity: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
    private fun command(activity: MainActivity, text: String) {
        activity.findViewById<EditText>(R.id.etCommand).setText(text); activity.findViewById<View>(R.id.btnSend).performClick()
    }
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { reader -> reader.readText().trim() }
    }

    @Test fun closedTerminalDefersOutputAndReopensWithNewestTranscript() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var hiddenRows = -1
            scenario.onActivity {
                assertFalse(expanded(it))
                hiddenRows = it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount
            }
            repeat(220) { vm().log("> rev27-hidden-$it") }
            waitUntil { vm().terminalLines.value?.lastOrNull() == "> rev27-hidden-219" }
            scenario.onActivity {
                assertEquals("Closed Console must not bind hundreds of rows", hiddenRows,
                    it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount)
                assertTrue(it.findViewById<TextView>(R.id.tvConsolePeek).text.contains("rev27-hidden-219"))
                it.findViewById<View>(R.id.btnTerminalOpen).performClick()
            }
            waitUi(scenario) {
                expanded(it) && it.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                    .adapter!!.itemCount == vm().terminalSnapshot().size
            }
            scenario.onActivity { it.findViewById<View>(R.id.btnConsoleClose).performClick() }
            waitUi(scenario) {
                BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel))
                    .state == BottomSheetBehavior.STATE_COLLAPSED
            }
            var beforeSecondBurst = -1
            scenario.onActivity {
                beforeSecondBurst = it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount
            }
            repeat(240) { vm().log("> rev27-second-$it") }
            waitUntil { vm().terminalLines.value?.lastOrNull() == "> rev27-second-239" }
            scenario.onActivity {
                assertEquals(beforeSecondBurst,
                    it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount)
                // Reopen immediately after a new line, before LiveData debounce.
                vm().log("> rev27-before-publish")
                it.findViewById<View>(R.id.btnTerminalOpen).performClick()
            }
            waitUi(scenario) {
                expanded(it) && it.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                    .adapter!!.itemCount == vm().terminalSnapshot().size
            }
            assertEquals("> rev27-before-publish", vm().terminalSnapshot().last())
            waitUi(scenario, "REV39 selectable console row") {
                it.findViewById<RecyclerView>(R.id.rvConsoleOutput).childCount > 0
            }
            scenario.onActivity {
                val view = it.findViewById<RecyclerView>(R.id.rvConsoleOutput).getChildAt(0)
                val line = view as TextView
                assertTrue("Visible Console lines must support native Select/Copy", line.isTextSelectable)
                assertTrue("No visible line text to copy", line.text.isNotBlank())
                // Test the actual visible TextView selection state used by
                // MainActivity's auto-follow guard, not just a policy Boolean.
                val span = line.text as Spannable
                Selection.setSelection(span, 0, minOf(3, span.length))
                val selected = MainActivity::class.java
                    .getDeclaredMethod("hasSelectedConsoleText").apply { isAccessible = true }
                assertEquals("Active text selection must block automatic following",
                    true, selected.invoke(it))
                Selection.removeSelection(span)
                assertEquals("Clearing selection must resume normal following",
                    false, selected.invoke(it))
                assertEquals("> rev27-before-publish", vm().terminalSnapshot().last())
            }
        }
    }

    @Test fun bareHostEchoRunsWithoutPrefixInAdbTerminal() {
        val previousWindow = prefs.getString("last_window", null)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var batchHint = ""
                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.tabAdb).performClick()
                    batchHint = activity.getString(
                        R.string.terminal_batch_syntax_hint, "echo local-terminal-fixture"
                    )
                    command(activity, "echo local-terminal-fixture")
                }
                waitUntil("bare host echo output in ADB tab") {
                    vm().terminalSnapshot().contains("> [Local] local-terminal-fixture")
                }
                assertFalse(
                    "A supported host command must not be rejected as ADB batch syntax",
                    vm().logSnapshot().contains(batchHint),
                )
            }
        } finally {
            prefs.edit().putString("last_window", previousWindow).commit()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun localWorkspaceCommandsPreserveFilesAndDirectoryAcrossRecreation() {
        if (!PermissionGate.hasStorage(context)) {
            val packageName = context.packageName
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                shell("appops set --uid $packageName MANAGE_EXTERNAL_STORAGE allow")
            } else {
                shell("pm grant $packageName android.permission.READ_EXTERNAL_STORAGE")
                shell("pm grant $packageName android.permission.WRITE_EXTERNAL_STORAGE")
            }
        }
        waitUntil("workspace storage access") { PermissionGate.hasStorage(context) }
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val sharedWorkspace = File(downloads, "NekoFlash").apply { mkdirs() }
        val fixture = Files.createTempDirectory(sharedWorkspace.toPath(), "local-terminal-").toFile()
        val sourceBytes = ByteArray(4_096) { (it * 13).toByte() }
        val existingBytes = byteArrayOf(11, 22, 33)
        val source = File(fixture, "source file.img")
        val copy = File(fixture, "copy file.img")
        val existing = File(fixture, "existing file.img")
        val moved = File(fixture, "moved file.img")
        val note = File(fixture, "release notes.txt")
        val noteLine = "> [Local] Workspace note from cat"
        try {
            source.writeBytes(sourceBytes)
            existing.writeBytes(existingBytes)
            note.writeText("Workspace note from cat\n")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun run(text: String) = scenario.onActivity { command(it, text) }
                run("local cd \"Download/NekoFlash/${fixture.name}\"")
                waitUntil("local cd completed") {
                    vm().localTerminalRunning.value != true &&
                        vm().terminalSnapshot().any { it.contains("~/Download/NekoFlash/${fixture.name}") }
                }

                run("local cp \"${source.name}\" \"${copy.name}\"")
                waitUntil("local cp published") { copy.isFile && vm().localTerminalRunning.value != true }
                assertArrayEquals(sourceBytes, copy.readBytes())

                run("local cp \"${source.name}\" \"${existing.name}\"")
                waitUi(scenario, "overwrite confirmation") {
                    (field(it, "localOverwriteDialog") as? AlertDialog)?.isShowing == true
                }
                scenario.recreate()
                waitUi(scenario, "restored overwrite confirmation") {
                    (field(it, "localOverwriteDialog") as? AlertDialog)?.isShowing == true
                }
                scenario.onActivity {
                    (field(it, "localOverwriteDialog") as AlertDialog)
                        .getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
                }
                waitUntil("local overwrite declined") { vm().localTerminalRunning.value != true }
                assertArrayEquals(existingBytes, existing.readBytes())
                assertArrayEquals(sourceBytes, source.readBytes())

                run("local pwd")
                waitUntil("retained working directory") {
                    val current = vm().localShell.workingDirectory
                    vm().localTerminalRunning.value != true &&
                        current?.canonicalFile == fixture.canonicalFile &&
                        current?.let { vm().terminalSnapshot().contains("> [Local] ${it.path}") } == true
                }
                run("local mv \"${copy.name}\" \"${moved.name}\"")
                waitUntil("local mv published") {
                    moved.isFile && !copy.exists() && vm().localTerminalRunning.value != true
                }
                assertArrayEquals(sourceBytes, moved.readBytes())

                run("local cat \"${note.name}\"")
                waitUntil("local cat output") {
                    vm().localTerminalRunning.value != true && vm().terminalSnapshot().contains(noteLine)
                }
                scenario.onActivity {
                    command(it, "local clear")
                    assertFalse(vm().terminalSnapshot().contains(noteLine))
                    assertTrue(vm().logSnapshot().contains(noteLine))
                }
            }
        } finally {
            instrumentation.runOnMainSync { vm().cancelLocalTerminalCommand() }
            waitUntil("workspace command cleanup") { vm().localTerminalRunning.value != true }
            fixture.deleteRecursively()
        }
    }

    @Test fun shellOperationCannotCollapseTerminalOrOpenProgressDialog() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal expanded") { expanded(it) }
            // Keep activation observable: immediate no-device failure can coalesce true/false.
            @Suppress("UNCHECKED_CAST")
            val active = DeviceViewModel::class.java.getDeclaredField("_operationActive").apply { isAccessible = true }.get(vm()) as MutableLiveData<Boolean>
            scenario.onActivity { active.value = true }
            waitUi(scenario) { it.findViewById<View>(R.id.terminalOperationStatus).isShown }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertTrue("Operation activation collapsed terminal", expanded(it))
                visible(it.findViewById(R.id.btnTerminalStop))
                assertFalse((field(it, "operationCenterDialog") as BottomSheetDialog).isShowing)
                it.findViewById<View>(R.id.btnConsoleClose).performClick()
            }
            waitUi(scenario) { BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_COLLAPSED }
            assertTrue("Closing the terminal cancelled the operation", active.value == true)
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal expanded") { expanded(it) }
            scenario.onActivity {
                it.findViewById<View>(R.id.btnTerminalStop).performClick()
                assertEquals(true, field(it, "operationCancelRequested"))
                assertFalse(it.findViewById<View>(R.id.btnTerminalStop).isEnabled)
                active.value = false
                command(it, "adb shell id")
            }
            waitUntil { vm().terminalSnapshot().any { it.startsWith("ERROR:") } }
            // REV52 rejects an ADB shell with no USB *before* creating a
            // service operation, PREPARING checkpoint, or completion card.
            // The old fixture waited for a service completion which cannot
            // happen by design. Keep the UI regression and verify rejection.
            scenario.onActivity { vm().withTerminalCommand { vm().runAdbShell("id") } }
            waitUntil("REV52 no-USB Shell admission") {
                vm().terminalSnapshot().any { it.contains("Command was not sent.") }
            }
            scenario.onActivity {
                assertTrue("Rejected command collapsed terminal", expanded(it))
                assertFalse((field(it, "operationCenterDialog") as BottomSheetDialog).isShowing)
                assertFalse("Rejected command left an operation active", vm().operationActive.value == true)
                assertFalse("No-USB rejection created an operation result", vm().operationProgress.value?.finished == true)
                assertFalse("No-USB rejection persisted PREPARING", File(context.filesDir, "execution-state/last-operation.properties").exists())
                assertTrue(vm().terminalSnapshot().any { line -> line == "> adb shell id" })
                assertTrue(vm().terminalSnapshot().any { line -> line.contains("Command was not sent.") })
                vm().log("Routine connection inventory fixture")
                DeviceViewModel::class.java.getDeclaredMethod("notifyLogStorageFailure", Exception::class.java)
                    .apply { isAccessible = true }.invoke(vm(), java.io.IOException("fixture full disk"))
                assertTrue(vm().terminalSnapshot().any { line -> line.startsWith("❌ Diagnostic storage error:") })
            }
            assertFalse(vm().terminalSnapshot().contains("Routine connection inventory fixture"))
            assertTrue(vm().logSnapshot().contains("Routine connection inventory fixture"))
            scenario.onActivity { vm().clearTerminal(); command(it, "adb devices") }
            waitUntil { vm().terminalSnapshot().any { it == "> adb devices" } }
            AndroidUiCapture.save(scenario, "terminal-command.png")
            scenario.onActivity { it.findViewById<View>(R.id.btnConsoleClose).performClick() }
            waitUi(scenario) { BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_COLLAPSED }
            assertFalse(vm().operationActive.value!!)
        }
    }
    /**
     * Use the platform Settings API on Q+ to notify ActivityManager of the
     * configuration change, then wait for the Activity's actual Resources.
     * Writing the settings database just before launch can race with the
     * configuration observer on API 34.
     */
    private fun setFontScaleForTest(value: Float) {
        if (Build.VERSION.SDK_INT >= 29) {
            val automation = instrumentation.uiAutomation
            automation.adoptShellPermissionIdentity()
            try {
                assertTrue("Cannot set font scale", Settings.System.putFloat(
                    instrumentation.context.contentResolver, Settings.System.FONT_SCALE, value))
            } finally {
                automation.dropShellPermissionIdentity()
            }
        } else {
            shell("settings put system font_scale $value")
        }
    }

    private fun showCommandIme(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val input = activity.findViewById<EditText>(R.id.etCommand)
            input.requestFocus()
            WindowInsetsControllerCompat(activity.window, input).show(WindowInsetsCompat.Type.ime())
        }
        waitUi(scenario, "command keyboard visible") {
            ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
    }

    private fun checkRenderedCommand(scenario: ActivityScenario<MainActivity>, token: String) {
        waitUntil("invalid command reached the retained transcript") {
            vm().terminalSnapshot().any { it.startsWith("❌") && it.contains(token) }
        }
        scenario.onActivity { activity ->
            WindowInsetsControllerCompat(activity.window, activity.findViewById(R.id.rootCoordinator))
                .hide(WindowInsetsCompat.Type.ime())
        }
        try {
            waitUi(scenario, "command result rendered below the terminal header") { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                // Some Android 14 IMEs keep the visible-insets flag true even
                // after a hide request. That does not mean terminal rows are
                // missing. Assert actual on-screen geometry and rendered text,
                // including if the keyboard remains open after the command.
                val outputRect = Rect()
                output.isShown && output.height > 0 &&
                    output.getGlobalVisibleRect(outputRect) && outputRect.height() > 0 &&
                    output.adapter!!.itemCount == vm().terminalSnapshot().size &&
                    (0 until output.childCount).any { index ->
                        val row = output.getChildAt(index) as? TextView
                        val rowRect = Rect()
                        row != null && row.text.contains(token) &&
                            row.getGlobalVisibleRect(rowRect) && rowRect.height() > 0
                    }
            }
        } catch (failure: IllegalStateException) {
            // Do not weaken the visible-render assertion. Preserve enough
            // evidence to distinguish a stale adapter, off-screen row,
            // still-visible IME, or an incorrectly restored Material sheet.
            var diagnosis = "UI unavailable"
            scenario.onActivity { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                val root = activity.findViewById<View>(R.id.rootCoordinator)
                val panel = activity.findViewById<View>(R.id.consolePanel)
                val transcript = vm().terminalSnapshot()
                val visibleRows = (0 until output.childCount).mapNotNull { index ->
                    (output.getChildAt(index) as? TextView)?.text?.toString()
                }
                diagnosis = "token=$token, " +
                    "orientation=${activity.resources.configuration.orientation}, " +
                    "ime=${ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime())}, " +
                    "sheetState=${BottomSheetBehavior.from(panel).state}, " +
                    "controllerExpanded=${(field(activity, "consoleDockController") as ConsoleDockController).isExpanded}, " +
                    "rootHeight=${root.height}, bodyHeight=${activity.findViewById<View>(R.id.consoleBody).height}, " +
                    "outputHeight=${output.height}, outputChildren=${output.childCount}, " +
                    "adapterCount=${output.adapter?.itemCount}, transcriptCount=${transcript.size}, " +
                    "transcriptContainsToken=${transcript.any { it.contains(token) }}, " +
                    "visibleContainsToken=${visibleRows.any { it.contains(token) }}, " +
                    "visibleTail=${visibleRows.takeLast(3)}, transcriptTail=${transcript.takeLast(3)}"
            }
            throw IllegalStateException("${failure.message}; ${diagnosis}", failure)
        }
        scenario.onActivity { activity ->
            assertTrue((field(activity, "consoleDockController") as ConsoleDockController).isExpanded)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.tvConsolePeek).visibility)
            assertEquals(activity.getString(R.string.layout_icon_down),
                activity.findViewById<TextView>(R.id.tvConsoleToggle).text.toString())
            visible(activity.findViewById(R.id.btnConsoleLogs))
            visible(activity.findViewById(R.id.btnConsoleClose))
            visible(activity.findViewById(R.id.etCommand))
            assertTrue(activity.findViewById<RecyclerView>(R.id.rvConsoleOutput).height > 0)
        }
    }

    @Test fun backAfterSuccessfulImeShowDoesNotReopenKeyboard() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal expanded with keyboard") { activity ->
                expanded(activity) && ViewCompat.getRootWindowInsets(activity.findViewById(R.id.rootCoordinator))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            scenario.onActivity { activity ->
                // Use the app's Back path. A raw InsetsController.hide while
                // leaving the editor focused can independently trigger Android
                // 8's implicit IME show and does not exercise controller hide.
                val editor = activity.findViewById<EditText>(R.id.etCommand)
                assertTrue(editor.hasFocus())
                assertTrue((field(activity, "consoleDockController") as ConsoleDockController).handleBack())
                assertFalse(editor.hasFocus())
            }
            waitUi(scenario, "keyboard hidden after successful show") { activity ->
                ViewCompat.getRootWindowInsets(activity.findViewById(R.id.rootCoordinator))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) != true
            }
            // Observe beyond the controller's 180ms retry, not a larger timeout
            // for the existing rotation/visible-output assertions.
            Thread.sleep(350)
            scenario.onActivity { activity ->
                assertFalse("An obsolete show retry reopened the keyboard",
                    ViewCompat.getRootWindowInsets(activity.findViewById(R.id.rootCoordinator))
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true)
                assertTrue(expanded(activity))
            }
        }
    }

    @Test fun commandsAfterRotationRenderInTheBodyAndKeepTheExpandedHeader() {
        // Use a parser-level Fastboot error. Unknown Fastboot commands are
        // forwarded as raw wire commands and correctly require a USB device,
        // while this UI test intentionally runs without one.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal initially expanded") { expanded(it) }
            showCommandIme(scenario)
            scenario.onActivity { command(it, "fastboot -S invalid_до_поворота49 getvar product") }
            checkRenderedCommand(scenario, "до_поворота49")

            // Keep IME open while rotating, then send through the normal Send
            // button without touching Open again (which could mask the bug).
            showCommandIme(scenario)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            waitUi(scenario, "landscape restored") {
                it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && expanded(it)
            }
            showCommandIme(scenario)
            scenario.onActivity { command(it, "fastboot -S invalid_горизонталь49 getvar product") }
            checkRenderedCommand(scenario, "горизонталь49")
            AndroidUiCapture.save(scenario, "terminal-rotated-command-landscape.png")

            showCommandIme(scenario)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            waitUi(scenario, "portrait restored") {
                it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && expanded(it)
            }
            showCommandIme(scenario)
            scenario.onActivity { command(it, "fastboot -S invalid_портрет49 getvar product") }
            checkRenderedCommand(scenario, "портрет49")
            scenario.recreate()
            scenario.onActivity { command(it, "fastboot -S invalid_пересоздание49 getvar product") }
            checkRenderedCommand(scenario, "пересоздание49")
            AndroidUiCapture.save(scenario, "terminal-rotated-command-portrait.png")

            // Material's real Parcelable restore changes its state silently.
            // Reproduce that boundary and check a no-op Open catches up rows.
            var savedSheet: android.os.Parcelable? = null
            scenario.onActivity { activity ->
                val panel = activity.findViewById<View>(R.id.consolePanel)
                val parent = activity.findViewById<CoordinatorLayout>(R.id.rootCoordinator)
                val behavior = BottomSheetBehavior.from(panel)
                savedSheet = behavior.onSaveInstanceState(parent, panel)
                (field(activity, "consoleDockController") as ConsoleDockController).collapse()
            }
            waitUi(scenario, "terminal collapsed before restoring Material state") {
                BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_COLLAPSED
            }
            scenario.onActivity { activity ->
                val panel = activity.findViewById<View>(R.id.consolePanel)
                val parent = activity.findViewById<CoordinatorLayout>(R.id.rootCoordinator)
                BottomSheetBehavior.from(panel).onRestoreInstanceState(parent, panel, requireNotNull(savedSheet))
                activity.findViewById<View>(R.id.btnTerminalOpen).performClick()
                command(activity, "fastboot -S invalid_восстановление49 getvar product")
            }
            checkRenderedCommand(scenario, "восстановление49")
        }
    }

    @Test fun terminalControlsRemainReachableWithImeRotationAndLargeFont() {
        // Reading Settings through the instrumentation package throws a UID
        // ownership SecurityException on API 26; shell is valid across APIs.
        val oldScale = shell("settings get system font_scale").toFloatOrNull() ?: 1f
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                setFontScaleForTest(1.3f)
                waitUi(scenario) { it.resources.configuration.fontScale >= 1.29f }
                scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
                waitUi(scenario, "terminal expanded with visible IME") {
                    expanded(it) && ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                scenario.onActivity {
                    visible(it.findViewById(R.id.btnConsoleClose)); visible(it.findViewById(R.id.etCommand)); visible(it.findViewById(R.id.btnSend))
                    val editor = it.findViewById<PtyInputEditText>(R.id.etCommand)
                    val info = EditorInfo()
                    assertNotNull("Command input connection missing", editor.onCreateInputConnection(info))
                    assertTrue("IME must not open a separate fullscreen editor",
                        info.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
                    assertTrue("IME must remain inline on rotation",
                        info.imeOptions and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
                    editor.setText("adb shell echo draft")
                }
                AndroidUiCapture.save(scenario, "terminal-keyboard.png")
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitUi(scenario) { ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))?.isVisible(WindowInsetsCompat.Type.ime()) != true }
                scenario.recreate(); waitUi(scenario, "terminal expanded") { expanded(it) }
                scenario.onActivity {
                    assertEquals("adb shell echo draft", it.findViewById<EditText>(R.id.etCommand).text.toString())
                    it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                waitUi(scenario, "expanded landscape terminal") {
                    expanded(it) && it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                }
                waitUi(scenario, "landscape terminal aligned below USB header") { activity ->
                    activity.findViewById<View>(R.id.consolePanel).top ==
                        activity.findViewById<View>(R.id.usbHeader).bottom
                }
                // API34 can report LANDSCAPE and STATE_EXPANDED before its
                // final system-bar/IME inset frame. Preserve the strict full
                // visibility assertion, but wait for the final viewport.
                var landscapeVisibility = "not measured"
                waitUi(scenario, { "landscape terminal controls fully visible [$landscapeVisibility]" }) { activity ->
                    val root = activity.findViewById<View>(R.id.rootCoordinator)
                    val panel = activity.findViewById<View>(R.id.consolePanel)
                    val body = activity.findViewById<View>(R.id.consoleBody)
                    val inputBar = activity.findViewById<View>(R.id.consoleInputBar)
                    val controls = listOf(
                        activity.findViewById<View>(R.id.btnConsoleClose),
                        activity.findViewById<View>(R.id.etCommand)
                    )
                    val visibility = controls.map { view ->
                        val rect = Rect()
                        val fullyVisible = view.isShown && view.getGlobalVisibleRect(rect) &&
                            rect.width() == view.width && rect.height() == view.height
                        "${activity.resources.getResourceEntryName(view.id)}=${fullyVisible}" +
                            "(${view.width}x${view.height}, visible=${rect.width()}x${rect.height()})"
                    }
                    landscapeVisibility = "root=${root.width}x${root.height}, " +
                        "panelTop=${panel.top}, usbBottom=${activity.findViewById<View>(R.id.usbHeader).bottom}, " +
                        "panel=${panel.width}x${panel.height}, body=${body.top}..${body.bottom}/h${body.height}, " +
                        "input=${inputBar.top}..${inputBar.bottom}/h${inputBar.height}, " + visibility.joinToString()
                    controls.all { view ->
                        val rect = Rect()
                        view.isShown && view.getGlobalVisibleRect(rect) &&
                            rect.width() == view.width && rect.height() == view.height
                    }
                }
                scenario.onActivity {
                    visible(it.findViewById(R.id.btnConsoleClose))
                    val editor = it.findViewById<PtyInputEditText>(R.id.etCommand)
                    visible(editor)
                    assertEquals("Draft must survive rotation", "adb shell echo draft", editor.text.toString())
                    val info = EditorInfo()
                    assertNotNull(editor.onCreateInputConnection(info))
                    assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
                    assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
                }
                AndroidUiCapture.save(scenario, "terminal-landscape.png")
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                waitUi(scenario, "portrait restored") {
                    it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                }
                // Regression: a focused command editor must not reopen the
                // collapsed sheet from a delayed focus/insets notification.
                scenario.onActivity {
                    val editor = it.findViewById<EditText>(R.id.etCommand)
                    assertEquals("adb shell echo draft", editor.text.toString())
                    editor.requestFocus()
                    it.findViewById<View>(R.id.btnConsoleClose).performClick()
                }
                waitUi(scenario, "explicit terminal close") {
                    BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel))
                        .state == BottomSheetBehavior.STATE_COLLAPSED
                }
                Thread.sleep(350)
                scenario.onActivity {
                    assertFalse("Terminal reopened after IME focus callback", expanded(it))
                    assertFalse("Close must relinquish editor focus",
                        it.findViewById<EditText>(R.id.etCommand).hasFocus())
                    assertEquals("Draft must not be cleared by Close",
                        "adb shell echo draft", it.findViewById<EditText>(R.id.etCommand).text.toString())
                }

                // Repeated explicit open/close immediately after rotation used
                // to race with bottom-sheet layout and delayed IME callbacks.
                // This is a state regression, not an emulator jank benchmark.
                repeat(3) { cycle ->
                    scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
                    waitUi(scenario, "REV34 terminal reopen cycle $cycle") { expanded(it) }
                    scenario.onActivity {
                        visible(it.findViewById(R.id.btnConsoleClose))
                        visible(it.findViewById(R.id.etCommand))
                        assertEquals("Draft changed on reopening", "adb shell echo draft",
                            it.findViewById<EditText>(R.id.etCommand).text.toString())
                        it.findViewById<View>(R.id.btnConsoleClose).performClick()
                    }
                    waitUi(scenario, "REV34 terminal close cycle $cycle") {
                        BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel))
                            .state == BottomSheetBehavior.STATE_COLLAPSED &&
                            !it.findViewById<EditText>(R.id.etCommand).hasFocus()
                    }
                }
                Thread.sleep(350)
                scenario.onActivity {
                    assertFalse("Late IME callback reopened terminal after repeated Close", expanded(it))
                    assertEquals("Command draft changed after repeated Close", "adb shell echo draft",
                        it.findViewById<EditText>(R.id.etCommand).text.toString())
                }
            } finally {
                setFontScaleForTest(oldScale)
                waitUi(scenario) { kotlin.math.abs(it.resources.configuration.fontScale - oldScale) < 0.02f }
            }
        }
    }
    @Test fun ptyImeComposingDeletionUnicodeAndPasteDoNotRequireUsb() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "REV38 PTY editor visible") { expanded(it) }
            scenario.onActivity { activity ->
                val editor = activity.findViewById<PtyInputEditText>(R.id.etCommand)
                val sent = mutableListOf<ByteArray>()
                editor.configurePty(
                    rawMode = { true },
                    sink = { bytes -> sent.add(bytes.copyOf()); true }
                )
                try {
                    val input = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
                    assertTrue(input.setComposingText("прив", 1))
                    assertTrue(input.deleteSurroundingTextInCodePoints(1, 0))
                    assertTrue(input.setComposingText("при", 1))
                    assertTrue(input.commitText("привет 🌙", 1))
                    assertEquals(3, sent.size)
                    assertArrayEquals("прив".toByteArray(Charsets.UTF_8), sent[0])
                    assertArrayEquals(byteArrayOf(PtyInputDelta.DEL.toByte()), sent[1])
                    assertArrayEquals("вет 🌙".toByteArray(Charsets.UTF_8), sent[2])

                    // Both sides of the cursor must be processed, and an
                    // emoji is one code point even if it spans two UTF-16 units.
                    assertTrue(input.setComposingText("🌙", 1))
                    assertTrue(input.deleteSurroundingText(1, 2))
                    assertArrayEquals(byteArrayOf(PtyInputDelta.DEL.toByte()) +
                        "\u001B[3~\u001B[3~".toByteArray(Charsets.US_ASCII), sent.last())
                    assertTrue(input.commitText("✨", 1))
                    assertArrayEquals("✨".toByteArray(Charsets.UTF_8), sent.last())

                    // Test the actual Android context-menu paste route,
                    // not only IME commitText. Never read the user's clipboard.
                    val clipboard = activity.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("REV38 fixture", "echo Байт\n"))
                    assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
                    assertArrayEquals("echo Байт\n".toByteArray(Charsets.UTF_8), sent.last())
                    if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                    else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))

                    assertTrue(input.performEditorAction(EditorInfo.IME_ACTION_SEND))
                    assertArrayEquals(byteArrayOf('\n'.code.toByte()), sent.last())
                    assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
                    assertArrayEquals("\u001B[A".toByteArray(Charsets.UTF_8), sent.last())
                    assertTrue("Raw input must not leave a host command draft", editor.text.isNullOrEmpty())

                    // A rejected write must not advance the IME composition.
                    editor.configurePty(rawMode = { true }, sink = { false })
                    val rejected = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
                    assertFalse(rejected.setComposingText("пароль", 1))
                    editor.configurePty(rawMode = { true },
                        sink = { bytes -> sent.add(bytes.copyOf()); true })
                    assertTrue(rejected.commitText("пароль", 1))
                    assertArrayEquals("пароль".toByteArray(Charsets.UTF_8), sent.last())

                    // When raw mode ends, the same connection remains a
                    // normal Android EditText, not a phantom remote PTY.
                    editor.configurePty(rawMode = { false }, sink = { false })
                    assertTrue(rejected.commitText("local", 1))
                    assertTrue(editor.text.toString().contains("local"))
                } finally {
                    editor.configurePty(
                        rawMode = { vm().isInteractiveAdbShellActive() },
                        sink = { bytes -> vm().sendInteractiveAdbShellBytes(bytes) }
                    )
                    editor.text?.clear()
                }
            }
        }
    }

    @Test fun providerImportPreservesExistingFileAndCopiesExactBytes() {
        File(workspace, "provider_image.img").writeText("old image")
        instrumentation.runOnMainSync { assertTrue(vm().importWorkspaceFile(uri, workspace)) }
        waitUntil { !vm().workspaceImport.isBusy }
        assertEquals(WorkspaceImportController.Phase.COMPLETED, vm().workspaceImport.state.value!!.phase)
        assertEquals("old image", File(workspace, "provider_image.img").readText())
        assertArrayEquals(ByteArray(8192) { (it % 251).toByte() }, File(workspace, "provider_image-1.img").readBytes())
        assertFalse(File(workspace, ".nekoflash-import-${context.packageName}/pending.part").exists())
    }
    @Test fun incorrectProviderSizeFailsWithoutPublishingPartialFile() {
        instrumentation.runOnMainSync { assertTrue(vm().importWorkspaceFile(uri.buildUpon().path("image").build(), workspace)) }
        waitUntil { !vm().workspaceImport.isBusy }
        assertEquals(WorkspaceImportController.Phase.FAILED, vm().workspaceImport.state.value!!.phase)
        assertFalse(File(workspace, "provider_image.img").exists())
        assertFalse(File(workspace, ".nekoflash-import-${context.packageName}/pending.part").exists())
    }
    @Test fun slowPipeImportSurvivesRotationAndCancelsWithoutReopeningSource() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue(vm().importWorkspaceFile(uri.buildUpon().path("slow").build(), workspace)) }
            waitUntil { vm().workspaceImport.state.value?.copied == 4096L }
            scenario.onActivity { assertFalse(vm().runWorkspaceMaintenanceIfIdle { fail("Cleanup ran during import") }) }
            scenario.recreate()
            waitUi(scenario) { (field(it, "importDialog") as? AlertDialog)?.isShowing == true }
            assertEquals(1, resolver.call(uri, "stats", null, null)!!.getInt("opens"))
            AndroidUiCapture.save(scenario, "import-copying.png")
            scenario.onActivity { (field(it, "importDialog") as AlertDialog).getButton(DialogInterface.BUTTON_NEGATIVE).performClick() }
            waitUntil { !vm().workspaceImport.isBusy }
            assertEquals(WorkspaceImportController.Phase.CANCELLED, vm().workspaceImport.state.value!!.phase)
            assertFalse(File(workspace, "provider_image.img").exists())
            assertFalse(File(workspace, ".nekoflash-import-${context.packageName}/pending.part").exists())
            AndroidUiCapture.save(scenario, "import-cancelled.png")
            scenario.onActivity {
                assertTrue(vm().runWorkspaceMaintenanceIfIdle { })
                (field(it, "importDialog") as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitUntil { vm().workspaceImport.state.value == null }
        }
    }
}
