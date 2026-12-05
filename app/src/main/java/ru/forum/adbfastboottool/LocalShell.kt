package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.util.EnumSet
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class LocalShell(
    private val availableSpace: (File) -> Long,
    initialHome: File? = null,
    private val shellExecutable: File = File("/system/bin/sh"),
) {
    data class Output(
        val directory: File?,
        val lines: List<String>,
        val clearTerminal: Boolean = false,
        val exitCode: Int = 0,
        val streamedOutput: Boolean = false,
    )

    private data class CommandResult(
        val exitCode: Int,
        val lines: List<String> = emptyList(),
        val clearTerminal: Boolean = false,
        val diagnostics: List<String> = emptyList(),
        val streamedOutput: Boolean = false,
    )

    private val lock = Mutex()
    @Volatile private var home: File? = initialHome?.let(::normalizeFile)
    @Volatile private var cwd: File? = home
    @Volatile private var previousCwd: File? = null
    @Volatile private var sharedWorkspace: File? = null

    init {
        home?.let { check(it.isDirectory || it.mkdirs()) { "Cannot create terminal HOME: $it" } }
    }

    val homeDirectory: File? get() = home
    val workingDirectory: File? get() = cwd

    /** HOME remains private; the public workspace is exposed through a private-side link. */
    fun configureHome(homeDirectory: File, publicWorkspace: File?) {
        check(homeDirectory.isDirectory || homeDirectory.mkdirs()) { "Cannot create terminal HOME: $homeDirectory" }
        home = normalizeFile(homeDirectory)
        sharedWorkspace = publicWorkspace?.let(::normalizeFile)
        if (cwd == null) cwd = home
        publicWorkspace?.let { shared ->
            require(shared.isDirectory || shared.mkdirs()) {
                "Cannot prepare shared NekoFlash folder: $shared"
            }
            val downloads = File(homeDirectory, "Download")
            require(downloads.isDirectory || downloads.mkdirs()) {
                "Cannot prepare HOME/Download: $downloads"
            }
            val alias = File(downloads, shared.name)
            if (!Files.exists(alias.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.createSymbolicLink(alias.toPath(), shared.toPath()) }
                    .getOrElse { throw IllegalStateException("Cannot create shared-folder symlink $alias -> $shared: ${it.message}", it) }
            } else if (Files.isSymbolicLink(alias.toPath())) {
                val linkedTarget = alias.toPath().toRealPath()
                require(linkedTarget == shared.toPath().toRealPath()) {
                    "HOME shared-folder link points elsewhere: $alias"
                }
            } else {
                require(alias.canonicalFile == shared.canonicalFile) {
                    "HOME/Download/${shared.name} already exists and is not the expected symlink"
                }
            }
        }
    }

    fun prompt(directory: File? = cwd): String {
        val root = home ?: return (directory ?: File(".")).absolutePath
        val current = normalizeFile(directory ?: root).toPath()
        val homePath = normalizeFile(root).toPath()
        return if (current == homePath) "~" else if (current.startsWith(homePath)) {
            "~/" + homePath.relativize(current).toString()
        } else current.toString()
    }

    fun quickOutput(line: String, help: List<String> = HELP): Output? = when (line.trim()) {
        "", "help" -> Output(cwd, help)
        "clear" -> Output(cwd, emptyList(), clearTerminal = true)
        else -> null
    }

    fun requiresWorkspace(line: String): Boolean = line.trim().let {
        it.isNotEmpty() && it != "help" && it != "clear"
    }

    private data class ShellInvocation(val name: String, val command: String)

    /**
     * Detects a shell command only when sh/bash is the first executable.
     * Plain script arguments are passed directly to the configured system shell;
     * command substitution and other shell operators retain the original text
     * and are evaluated through `-c`.
     */
    private fun extractShellInvocation(raw: String): ShellInvocation? {
        var clean = raw.trim()
        if (clean.startsWith("local") && clean.getOrNull(5)?.isWhitespace() == true) {
            clean = clean.substring(5).trimStart()
        }
        val separator = clean.indexOfFirst(Char::isWhitespace)
        if (separator <= 0) return null
        val name = clean.substring(0, separator)
        if (name !in SHELL_COMMANDS) return null
        if (clean.substring(separator).isBlank()) return null
        return ShellInvocation(name, clean)
    }

    private fun requiresSystemShellEvaluation(command: String): Boolean {
        var quote: Char? = null
        var escaped = false
        var index = 0
        while (index < command.length) {
            val character = command[index]
            when {
                escaped -> escaped = false
                quote == '\'' -> if (character == '\'') quote = null
                quote == '"' -> when {
                    character == '\\' -> escaped = true
                    character == '"' -> quote = null
                    character == '$' || character == '`' -> return true
                }
                character == '\\' -> escaped = true
                character == '\'' || character == '"' -> quote = character
                command.startsWith("&&", index) || command.startsWith("||", index) ||
                    command.startsWith("$(", index) -> return true
                character in charArrayOf(';', '|', '>', '<', '&', '`', '$', '*', '?', '[') -> return true
            }
            index++
        }
        return false
    }

    private fun tokenize(line: String): List<FastbootCommandLine.Token> = try {
        FastbootCommandLine.tokenize(line)
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException("Unclosed quote or trailing escape in local command", error)
    }

    suspend fun execute(
        line: String,
        workspace: suspend () -> File?,
        cancellation: ImportCancellation = ImportCancellation(),
        onCopyProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
        confirmDelete: suspend (File) -> Boolean = { false },
        fastbootCommand: ((List<String>, File) -> FastbootShellBridge.Result)? = null,
        onShellOutput: (String) -> Unit = {},
        confirmOverwrite: suspend (File) -> Boolean,
    ): Output? = lock.withLock {
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            val checkCancelled = {
                context.ensureActive()
                cancellation.check()
            }
            checkCancelled()

            var activeHome = home
            if (activeHome == null) {
                activeHome = workspace()?.let(::normalizeFile) ?: return@withContext null
                require(activeHome.isDirectory) { "Terminal HOME is unavailable: $activeHome" }
                home = activeHome
                cwd = activeHome
            }

            val rawLine = line.trim()
            val explicitLocal = rawLine == "local" ||
                (rawLine.startsWith("local") && rawLine.getOrNull(5)?.isWhitespace() == true)
            val hostLine = if (explicitLocal) rawLine.removePrefix("local").trimStart() else rawLine
            if (hostLine.isEmpty()) return@withContext Output(cwd, HELP)

            if (explicitLocal && !requiresSystemShellEvaluation(hostLine)) {
                val tokens = tokenize(hostLine)
                val name = tokens.firstOrNull()?.value
                if (name != null && name in COMMANDS) {
                    val result = executeCommand(
                        name = name,
                        args = tokens.drop(1),
                        input = null,
                        root = activeHome,
                        directory = cwd ?: activeHome,
                        cancellation = cancellation,
                        checkCancelled = checkCancelled,
                        onCopyProgress = onCopyProgress,
                        confirmOverwrite = confirmOverwrite,
                        confirmDelete = confirmDelete,
                        fastbootCommand = fastbootCommand,
                        onShellOutput = onShellOutput,
                        onCommitted = {},
                    )
                    return@withContext Output(
                        directory = cwd ?: activeHome,
                        lines = result.lines,
                        clearTerminal = result.clearTerminal,
                        exitCode = result.exitCode,
                    )
                }
            }

            val command = runSystemShell(
                shellName = "sh",
                args = listOf("-c", hostLine),
                directory = cwd?.takeIf(File::isDirectory) ?: activeHome,
                fastbootCommand = fastbootCommand,
                onOutput = onShellOutput,
                checkCancelled = checkCancelled,
                reportWorkingDirectory = true,
            )
            Output(
                directory = cwd ?: activeHome,
                lines = command.second,
                exitCode = command.first,
                streamedOutput = true,
            )
        }
    }

    private suspend fun executeCommand(
        name: String,
        args: List<FastbootCommandLine.Token>,
        input: List<String>?,
        root: File?,
        directory: File?,
        cancellation: ImportCancellation,
        checkCancelled: () -> Unit,
        onCopyProgress: (Long, Long) -> Unit,
        confirmOverwrite: suspend (File) -> Boolean,
        confirmDelete: suspend (File) -> Boolean,
        fastbootCommand: ((List<String>, File) -> FastbootShellBridge.Result)?,
        onShellOutput: (String) -> Unit,
        onCommitted: (Output) -> Unit,
    ): CommandResult {
        if (name in SHELL_COMMANDS) {
            val shellResult = runSystemShell(
                shellName = name,
                args = args.map { it.value },
                directory = directory ?: home ?: File("."),
                fastbootCommand = fastbootCommand,
                onOutput = onShellOutput,
                checkCancelled = checkCancelled,
            )
            return CommandResult(shellResult.first, shellResult.second, streamedOutput = true)
        }


        if (name == "clear") {
            require(input == null && args.isEmpty()) { "Usage: clear" }
            return CommandResult(0, clearTerminal = true)
        }

        if (name == "echo") return CommandResult(0, listOf(args.joinToString(" ") { it.value }))
        if (name == "help") {
            require(args.isEmpty()) { "Usage: help" }
            return CommandResult(0, HELP)
        }


        if (name !in COMMANDS) return CommandResult(127, listOf("Unknown local command: $name") + HELP)

        val terminalHome = requireNotNull(root) { "Terminal HOME is unavailable" }
        val current = requireNotNull(directory)
        fun path(token: FastbootCommandLine.Token) = resolve(current, token)

        checkCancelled()
        return when (name) {
            "pwd" -> {
                require(input == null && args.isEmpty()) { "Usage: pwd" }
                CommandResult(0, listOf(current.path))
            }
            "cd" -> {
                require(input == null && args.size <= 1) { "Usage: cd [directory|-]" }
                val requested = args.firstOrNull()?.value
                val next = when (requested) {
                    null, "~" -> terminalHome
                    "-" -> previousCwd ?: throw IllegalArgumentException("Previous directory is not set")
                    else -> path(args.single())
                }
                require(next.isDirectory && next.canRead()) { "Not an accessible directory: $next" }
                val normalized = normalizeFile(next)
                cwd?.let { previous -> if (previous != normalized) previousCwd = previous }
                cwd = normalized
                CommandResult(0)
            }
            "ls" -> {
                require(input == null && args.size <= 1) { "Usage: ls [path]" }
                val item = args.firstOrNull()?.let(::path) ?: current
                CommandResult(0, listEntries(item, checkCancelled))
            }
            "find" -> {
                require(input == null) { "find does not accept pipeline input" }
                CommandResult(0, findEntries(args, current, checkCancelled))
            }
            "grep" -> {
                require(args.size in 1..2) { "Usage: grep TEXT [FILE] (or pipe input into grep)" }
                val matches = if (args.size == 2) {
                    require(input == null) { "grep FILE mode does not accept pipeline input" }
                    readTextLines(path(args[1]), args[0].value, checkCancelled)
                        .takeUnless { it == listOf("🔎 No matches") }.orEmpty()
                } else {
                    requireNotNull(input) { "Usage: grep TEXT FILE (or pipe input into grep)" }
                        .filter { checkCancelled(); it.contains(args[0].value) }
                        .take(MAX_OUTPUT_LINES)
                }
                CommandResult(if (matches.isEmpty()) 1 else 0, matches)
            }
            "cat" -> {
                require(args.size <= 1) { "Usage: cat [FILE] (or pipe input into cat)" }
                val lines = when {
                    args.isNotEmpty() -> {
                        require(input == null) { "cat FILE mode does not accept pipeline input" }
                        readTextLines(path(args.single()), null, checkCancelled)
                    }
                    input != null -> input.take(MAX_OUTPUT_LINES)
                    else -> throw IllegalArgumentException("Usage: cat FILE (or pipe input into cat)")
                }
                CommandResult(0, lines)
            }
            "mkdir" -> {
                require(input == null && args.size == 1) { "Usage: mkdir DIR" }
                val folder = path(args.single())
                requireMutablePath(folder)
                val output = Output(cwd, listOf("✅ Created directory: ${folder.path}"))
                cancellation.commit {
                    checkCancelled()
                    Files.createDirectory(folder.toPath())
                }
                onCommitted(output)
                CommandResult(0, output.lines)
            }
            "cp", "mv" -> {
                require(input == null && args.size == 2) { "Usage: $name SOURCE DEST" }
                val output = transfer(
                    move = name == "mv",
                    root = terminalHome,
                    source = path(args[0]),
                    destination = path(args[1]),
                    cancellation = cancellation,
                    checkCancelled = checkCancelled,
                    onCopyProgress = onCopyProgress,
                    confirmOverwrite = confirmOverwrite,
                    onCommitted = onCommitted,
                )
                CommandResult(if (output.lines.any { it.contains("Cancelled") }) 130 else 0, output.lines)
            }
            "rm" -> {
                require(input == null && args.size == 1 && !args.single().value.startsWith('-')) {
                    "Usage: rm FILE (directories and options are not supported)"
                }
                val file = path(args.single())
                require(!Files.isSymbolicLink(file.toPath())) { "Symbolic links cannot be removed: $file" }
                requireMutablePath(file)
                val before = attributes(file)
                require(before != null && before.isRegularFile) {
                    "Not a regular file: $file (directories and symbolic links are not removed)"
                }
                if (!confirmDelete(file)) return CommandResult(130, listOf("↩️ Cancelled; file was left untouched"))
                checkCancelled()
                val now = attributes(file)
                require(now != null && now.isRegularFile && now.fileKey() == before.fileKey() &&
                    now.lastModifiedTime() == before.lastModifiedTime() && now.size() == before.size()
                ) { "File changed before deletion. Run the command again." }
                val output = Output(cwd, listOf("✅ Removed ${file.name}"))
                cancellation.commit {
                    checkCancelled()
                    Files.delete(file.toPath())
                }
                onCommitted(output)
                CommandResult(0, output.lines)
            }
            else -> error("Command dispatch is incomplete: $name")
        }
    }

    private suspend fun runSystemShell(
        shellName: String,
        args: List<String>,
        directory: File,
        fastbootCommand: ((List<String>, File) -> FastbootShellBridge.Result)?,
        onOutput: (String) -> Unit,
        checkCancelled: () -> Unit,
        reportWorkingDirectory: Boolean = false,
    ): Pair<Int, List<String>> = coroutineScope {
        require(args.isNotEmpty()) { "Usage: $shellName SCRIPT [arguments] (interactive shells are not supported by this one-command terminal)" }
        val executable = shellExecutable
        require(executable.isFile && executable.canExecute()) { "System shell is unavailable: ${executable.path}" }
        val shellPath = executable.absolutePath
        val workingDirectory = directory.takeIf { it.isDirectory } ?: requireNotNull(home)
        val homeDirectory = requireNotNull(home) { "Terminal HOME is unavailable" }
        val binDirectory = File(homeDirectory, "bin")
        check(binDirectory.isDirectory || binDirectory.mkdirs()) { "Cannot create terminal bin directory" }
        val temporaryDirectory = File(homeDirectory, "tmp")
        check(temporaryDirectory.isDirectory || temporaryDirectory.mkdirs()) { "Cannot create terminal temporary directory" }
        val cwdStateFile = if (reportWorkingDirectory && args.size == 2 && args[0] == "-c") {
            File.createTempFile("cwd-", ".state", temporaryDirectory)
        } else null

        fun writeExecutable(name: String, content: String) {
            val file = File(binDirectory, name)
            if (!file.exists() || file.readText() != content) file.writeText(content)
            check(file.setExecutable(true, true) || file.canExecute()) { "Cannot make terminal helper executable: $file" }
        }

        writeExecutable("bash", "#!$shellPath\nexec \"$shellPath\" \"\$@\"\n")

        val bridge = fastbootCommand?.let { handler ->
            FastbootShellBridge { commandArgs, path -> handler(commandArgs, File(path)) }
        }
        try {
            if (bridge != null) {
                val dollar = '$'
                val shim = """#!$shellPath
if [ -z "${dollar}NEKOFLASH_FASTBOOT_PORT" ]; then
  echo 'NekoFlash: Fastboot bridge is unavailable' >&2
  exit 125
fi
if [ -x /system/bin/nc ]; then
  NC=/system/bin/nc
elif [ -x /system/bin/toybox ]; then
  NC="/system/bin/toybox nc"
else
  echo 'NekoFlash: Android netcat/toybox is unavailable' >&2
  exit 125
fi
reply=${dollar}(
  {
    printf '%s\n' "${dollar}NEKOFLASH_FASTBOOT_TOKEN"
    printf '%s\n' "${dollar}PWD"
    for arg do printf '%s\n' "${dollar}arg"; done
  } | ${dollar}NC 127.0.0.1 "${dollar}NEKOFLASH_FASTBOOT_PORT"
) || exit 125
nl='
'
case "${dollar}reply" in
  *"${dollar}nl"*) code="${dollar}{reply%%"${dollar}nl"*}"; body="${dollar}{reply#*"${dollar}nl"}" ;;
  *) code="${dollar}reply"; body='' ;;
esac
[ -z "${dollar}body" ] || printf '%s\n' "${dollar}body"
case "${dollar}code" in
  ''|*[!0-9]*) exit 125 ;;
  *) exit "${dollar}code" ;;
esac
"""
                writeExecutable("fastboot", shim)
            }

            val command = mutableListOf(executable.absolutePath)
            val processArgs = if (reportWorkingDirectory && args.size == 2 && args[0] == "-c") {
                listOf("-c", buildString {
                    append(args[1])
                    append("\n__nekoflash_status=\$?\n")
                    append("printf '%s' \"\$PWD\" > \"\$NEKOFLASH_CWD_FILE\"\n")
                    append("exit \"\$__nekoflash_status\"")
                })
            } else args
            command += processArgs
            val builder = ProcessBuilder(command)
                .directory(workingDirectory)
                .redirectErrorStream(true)
            val env = builder.environment()
            env["HOME"] = homeDirectory.absolutePath
            env["PWD"] = workingDirectory.absolutePath
            env["OLDPWD"] = previousCwd?.absolutePath ?: workingDirectory.absolutePath
            env["TMPDIR"] = temporaryDirectory.absolutePath
            env["SHELL"] = shellPath
            cwdStateFile?.let { env["NEKOFLASH_CWD_FILE"] = it.absolutePath }
            bridge?.let {
                env["NEKOFLASH_FASTBOOT_PORT"] = it.port.toString()
                env["NEKOFLASH_FASTBOOT_TOKEN"] = it.authToken
            }
            val paths = (SYSTEM_PATHS + binDirectory.absolutePath).distinct()
            env["PATH"] = paths.joinToString(":")
            env["LANG"] = "C.UTF-8"
            val process = try { builder.start() } catch (error: IOException) {
                throw IOException("Cannot start Android shell: ${error.message}", error)
            }
            val lines = mutableListOf<String>()
            var totalOutputChars = 0
            var truncationPublished = false
            try {
                val reader = async(Dispatchers.IO) {
                    process.inputStream.bufferedReader().useLines { sequence ->
                        sequence.forEach { rawLine ->
                            checkCancelled()
                            val rendered = rawLine.take(MAX_TEXT_PREVIEW_CHARS)
                            var publish: String? = null
                            synchronized(lines) {
                                if (lines.size < MAX_OUTPUT_LINES && totalOutputChars + rendered.length <= MAX_TEXT_OUTPUT_CHARS) {
                                    lines += rendered
                                    totalOutputChars += rendered.length
                                    publish = rendered
                                } else if (!truncationPublished && lines.size < MAX_OUTPUT_LINES) {
                                    val marker = "Output truncated after $MAX_OUTPUT_LINES lines / $MAX_TEXT_OUTPUT_CHARS characters"
                                    lines += marker
                                    totalOutputChars += marker.length
                                    truncationPublished = true
                                    publish = marker
                                }
                            }
                            publish?.let(onOutput)
                        }
                    }
                }
                val waiter = async(Dispatchers.IO) { process.waitFor() }
                val exitCode = waiter.await()
                reader.await()
                val nextDirectory = cwdStateFile?.takeIf(File::isFile)?.readText()
                    ?.takeIf(String::isNotEmpty)?.let(::File)?.takeIf(File::isDirectory)?.let(::normalizeFile)
                if (nextDirectory != null && nextDirectory != cwd) {
                    previousCwd = cwd
                    cwd = nextDirectory
                }
                exitCode to synchronized(lines) { lines.toList() }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            cwdStateFile?.delete()
            bridge?.close()
        }
    }

    private fun listEntries(item: File, checkCancelled: () -> Unit): List<String> {
        if (item.isFile) return listOf(item.name)
        require(item.isDirectory) { "No such file or directory: $item" }
        val names = Files.newDirectoryStream(item.toPath()).use { entries ->
            entries.asSequence().take(MAX_OUTPUT_LINES + 1).map {
                checkCancelled()
                it.fileName.toString()
            }.toList()
        }
        val listed = names.take(MAX_OUTPUT_LINES).sorted()
        return if (names.size > MAX_OUTPUT_LINES) listed + "… Directory listing limited to $MAX_OUTPUT_LINES entries."
        else listed.ifEmpty { listOf("📂 (empty directory)") }
    }

    private fun findEntries(
        args: List<FastbootCommandLine.Token>,
        directory: File,
        checkCancelled: () -> Unit,
    ): List<String> {
        var rootToken: FastbootCommandLine.Token? = null
        var namePattern: String? = null
        var type: Char? = null
        var maxDepth = DEFAULT_FIND_MAX_DEPTH
        var index = 0
        while (index < args.size) {
            when (val option = args[index].value) {
                "-name" -> {
                    namePattern = args.getOrNull(index + 1)?.value
                        ?: throw IllegalArgumentException("Usage: find [PATH] [-name PATTERN] [-type f|d] [-maxdepth N]")
                    index += 2
                }
                "-type" -> {
                    type = args.getOrNull(index + 1)?.value?.singleOrNull()
                        ?: throw IllegalArgumentException("find -type accepts f or d")
                    require(type == 'f' || type == 'd') { "find -type accepts f or d" }
                    index += 2
                }
                "-maxdepth" -> {
                    maxDepth = args.getOrNull(index + 1)?.value?.toIntOrNull()
                        ?: throw IllegalArgumentException("find -maxdepth requires a number from 0 to $MAX_FIND_DEPTH")
                    require(maxDepth in 0..MAX_FIND_DEPTH) {
                        "find -maxdepth must be between 0 and $MAX_FIND_DEPTH"
                    }
                    index += 2
                }
                else -> {
                    require(!option.startsWith('-') && rootToken == null) {
                        "Unsupported find option or extra path: $option"
                    }
                    rootToken = args[index]
                    index++
                }
            }
        }

        val root = rootToken?.let { resolve(directory, it) } ?: directory
        require(Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "No such path: $root" }
        val matcher = namePattern?.let { pattern ->
            runCatching { FileSystems.getDefault().getPathMatcher("glob:$pattern") }
                .getOrElse { throw IllegalArgumentException("Invalid find name pattern: $pattern", it) }
        }
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val displayRoot = rootToken?.value ?: "."
        val matches = ArrayList<String>()
        var visited = 0
        var truncated = false

        fun collect(path: Path, attributes: BasicFileAttributes) {
            checkCancelled()
            visited++
            if (visited > MAX_FIND_VISITED) {
                truncated = true
                return
            }
            if (attributes.isSymbolicLink) return
            if (type == 'f' && !attributes.isRegularFile) return
            if (type == 'd' && !attributes.isDirectory) return
            if (matcher != null && !matcher.matches(path.fileName ?: path)) return
            if (matches.size == MAX_OUTPUT_LINES) {
                truncated = true
                return
            }
            val relative = rootPath.relativize(path.toAbsolutePath().normalize()).toString()
            matches += if (relative.isEmpty()) displayRoot else File(displayRoot, relative).path
        }

        val rootAttributes = Files.readAttributes(rootPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (rootAttributes.isSymbolicLink) return listOf("Symbolic links are not traversed by find.")
        if (!rootAttributes.isDirectory) {
            collect(rootPath, rootAttributes)
        } else {
            Files.walkFileTree(
                rootPath,
                EnumSet.noneOf(java.nio.file.FileVisitOption::class.java),
                maxDepth,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        checkCancelled()
                        collect(dir, attrs)
                        return if (truncated) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        collect(file, attrs)
                        return if (truncated) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                        if (file == rootPath) throw error
                        return FileVisitResult.SKIP_SUBTREE
                    }
                },
            )
        }

        val output = matches.sorted()
        return buildList {
            if (output.isEmpty()) add("No matches.") else addAll(output)
            if (truncated) add("… Search stopped at $MAX_FIND_VISITED entries or $MAX_OUTPUT_LINES results.")
        }
    }

    private fun readTextLines(file: File, query: String?, checkCancelled: () -> Unit): List<String> {
        require(file.isFile) { "Not a file: $file" }
        val lines = mutableListOf<String>()
        val outputLimit = if (query == null) "… Cat output limit reached." else "… Grep output limit reached."
        val literal = query.orEmpty()
        var outputChars = 0
        val preview = StringBuilder()
        val prefixes = literalPrefixes(literal)
        var matched = literal.isEmpty()
        var matchedOutsidePreview = false
        var abbreviated = false
        var prefixLength = 0

        fun collectLine(): Boolean {
            if (!matched) return true
            val display = if (!abbreviated) preview.toString() else buildString {
                if (matchedOutsidePreview) {
                    val excerpt = literal.take(MAX_TEXT_PREVIEW_CHARS)
                    val openingLength = MAX_TEXT_PREVIEW_CHARS - excerpt.length
                    append(preview, 0, openingLength)
                    if (openingLength > 0) append(" … ")
                    append(excerpt)
                } else {
                    append(preview)
                }
                append(" … [line abbreviated]")
            }
            if (lines.size == MAX_OUTPUT_LINES || outputChars + display.length > MAX_TEXT_OUTPUT_CHARS) return false
            lines.add(display)
            outputChars += display.length
            return true
        }

        file.reader().use { reader ->
            val chunk = CharArray(4_096)
            var previousWasCr = false
            while (true) {
                checkCancelled()
                val count = reader.read(chunk)
                if (count < 0) break
                for (index in 0 until count) {
                    val char = chunk[index]
                    if (char == '\n' && previousWasCr) {
                        previousWasCr = false
                        continue
                    }
                    previousWasCr = char == '\r'
                    if (char == '\n' || previousWasCr) {
                        if (!collectLine()) return lines + outputLimit
                        preview.clear()
                        matched = literal.isEmpty()
                        matchedOutsidePreview = false
                        abbreviated = false
                        prefixLength = 0
                    } else {
                        if (preview.length < MAX_TEXT_PREVIEW_CHARS) preview.append(char)
                        else abbreviated = true
                        if (!matched) {
                            while (prefixLength > 0 && char != literal[prefixLength]) {
                                prefixLength = prefixes[prefixLength - 1]
                            }
                            if (char == literal[prefixLength]) prefixLength++
                            if (prefixLength == literal.length) {
                                matched = true
                                matchedOutsidePreview = abbreviated
                            }
                        }
                    }
                }
            }
        }
        if (preview.isNotEmpty() && !collectLine()) return lines + outputLimit
        return lines.ifEmpty { listOf(if (query == null) "📄 (empty file)" else "🔎 No matches") }
    }

    private fun literalPrefixes(query: String): IntArray {
        val prefixes = IntArray(query.length)
        for (index in 1 until query.length) {
            var length = prefixes[index - 1]
            while (length > 0 && query[index] != query[length]) length = prefixes[length - 1]
            if (query[index] == query[length]) length++
            prefixes[index] = length
        }
        return prefixes
    }

    private suspend fun transfer(
        move: Boolean,
        root: File,
        source: File,
        destination: File,
        cancellation: ImportCancellation,
        checkCancelled: () -> Unit,
        onCopyProgress: (Long, Long) -> Unit,
        confirmOverwrite: suspend (File) -> Boolean,
        onCommitted: (Output) -> Unit,
    ): Output {
        require(source.isFile) { "Not a file: $source" }
        val target = normalizeFile(if (destination.isDirectory) File(destination, source.name) else destination)
        val targetDirectory = target.parentFile?.takeIf { it.isDirectory }
            ?: throw IllegalArgumentException("Destination folder does not exist: $target")
        if (move) requireMutablePath(source)
        requireMutablePath(target)
        val before = attributes(target)
        if (before != null) {
            require(before.isRegularFile && !Files.isSameFile(source.toPath(), target.toPath())) {
                "Invalid destination: $target"
            }
            if (!confirmOverwrite(target)) {
                return Output(cwd, listOf("↩️ Cancelled; existing file was left untouched"))
            }
        }

        checkCancelled()
        require(source.exists() && target.parentFile?.isDirectory == true) {
            "A path changed. Run the command again."
        }
        val staged = if (move) source else FilePublication.temporarySibling(target)
        try {
            if (!move) {
                source.inputStream().use { input ->
                    val size = input.channel.size()
                    onCopyProgress(0L, size)
                    staged.outputStream().use { output ->
                        LocalFileCopy.copy(
                            input = input,
                            output = output,
                            directory = targetDirectory,
                            expectedSize = size,
                            checkCancelled = checkCancelled,
                            onProgress = { copied -> onCopyProgress(copied, size) },
                            availableSpace = availableSpace,
                        )
                    }
                }
            }
            checkCancelled()
            require(target.parentFile?.isDirectory == true) { "Destination path changed: $target" }
            if (before != null) {
                val now = attributes(target)
                require(now != null && now.isRegularFile && now.fileKey() == before.fileKey() &&
                    now.lastModifiedTime() == before.lastModifiedTime() && now.size() == before.size()
                ) { "Destination changed. Run the command again: $target" }
            }
            val output = Output(cwd, listOf("✅ ${if (move) "Moved" else "Copied"} ${source.name} → ${target.path}"))
            cancellation.commit {
                checkCancelled()
                when {
                    before == null -> FilePublication.publishNew(staged, target)
                    move -> Files.move(staged.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    else -> FilePublication.replace(staged, target)
                }
            }
            onCommitted(output)
            return output
        } finally {
            if (!move) staged.delete()
        }
    }

    private fun requireMutablePath(path: File) {
        val normalized = path.canonicalFile.toPath()
        val protectedDirectories = listOfNotNull(
            home?.let { File(it, "logs") },
            sharedWorkspace?.let { File(it, "logs") },
        ).map { normalizeFile(it).toPath() }
        val containsStagingPath = normalized.any { segment ->
            segment.toString().startsWith(".nekoflash-")
        }
        require(protectedDirectories.none { normalized.startsWith(it) } && !containsStagingPath) {
            "Cannot modify an app-managed log or staging path: $path"
        }
    }

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun normalizeFile(file: File): File = file.toPath().toAbsolutePath().normalize().toFile()

    private fun resolve(directory: File, token: FastbootCommandLine.Token): File {
        val original = token.value
        require(original.isNotEmpty()) { "Path is empty" }
        val homeDirectory = requireNotNull(home) { "Terminal HOME is unavailable" }
        val homePath = homeDirectory.toPath()
        val homeValue = homeDirectory.absolutePath
        val value = original
            .replace("${'$'}{HOME}", homeValue)
            .replace("${'$'}HOME", homeValue)
        val raw = when {
            value == "~" -> homePath
            value.startsWith("~/") -> homePath.resolve(value.drop(2))
            File(value).isAbsolute -> File(value).toPath()
            else -> directory.toPath().resolve(value)
        }
        return raw.toAbsolutePath().normalize().toFile()
    }

    private fun splitOutsideQuotes(input: String, operator: String): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var quote: Char? = null
        var escaped = false
        var index = 0
        while (index < input.length) {
            val ch = input[index]
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                quote != null -> if (ch == quote) quote = null
                ch == '\'' || ch == '"' -> quote = ch
                input.startsWith(operator, index) -> {
                    parts += input.substring(start, index).trim()
                    index += operator.length
                    start = index
                    continue
                }
            }
            index++
        }
        require(quote == null && !escaped) { "Unclosed quote or trailing escape in local command" }
        parts += input.substring(start).trim()
        return parts
    }

    private companion object {
        const val MAX_OUTPUT_LINES = 200
        const val MAX_TEXT_PREVIEW_CHARS = 8_192
        const val MAX_TEXT_OUTPUT_CHARS = 65_536
        const val COMMAND_TIMEOUT_MS = 30_000L
        const val DEFAULT_FIND_MAX_DEPTH = 8
        const val MAX_FIND_DEPTH = 32
        const val MAX_FIND_VISITED = 10_000
        val SYSTEM_PATHS = listOf(
            "/system/bin", "/system/xbin", "/system_ext/bin", "/vendor/bin",
            "/vendor/xbin", "/product/bin", "/odm/bin",
        )
        val COMMANDS = setOf("pwd", "ls", "cd", "find", "grep", "cp", "mv", "mkdir", "cat", "rm")
        val STATEFUL_COMMANDS = setOf("cd", "clear")
        val SHELL_COMMANDS = setOf("sh", "bash")
        val HELP = listOf(
            "Android host commands run through /system/bin/sh and the system PATH.",
            "Examples: pwd, ls, cd, find, grep, cp, mv, mkdir, cat, rm, getprop.",
            "Use adb shell <command> for the connected Android device.",
            "Use fastboot <command> for the connected bootloader.",
        )

    }
}

internal fun extractLocalCommand(raw: String): String? {
    val clean = raw.trimStart()
    val separator = clean.indexOfFirst(Char::isWhitespace)
    val first = if (separator < 0) clean else clean.substring(0, separator)
    if (first == "local") return if (separator < 0) "" else clean.substring(separator).trimStart()
    if (hasUnsupportedShellSyntax(clean)) return null
    return when (first) {
        "help", "echo", "clear", "pwd", "ls", "cd", "find", "cat", "grep", "cp", "mv", "mkdir", "rm", "sh", "bash",
        "getprop", "id", "uname", "uptime", "whoami", "df", "ps", "date", "export" -> clean
        else -> null
    }
}

/**
 * Commands with both host and Android-device meanings stay in the selected ADB
 * context unless the user explicitly forces the host with `local`.
 */
private fun hasUnsupportedShellSyntax(line: String): Boolean {
    var quote: Char? = null
    var escaped = false
    var index = 0
    while (index < line.length) {
        val char = line[index]
        when {
            escaped -> escaped = false
            char == '\\' -> escaped = true
            quote != null -> if (char == quote) quote = null
            char == '\'' || char == '"' -> quote = char
            char == '>' || char == '<' || char == ';' || char == '`' -> return true
            line.startsWith("||", index) -> return true
            line.startsWith("&&", index) -> index++
            char == '&' -> return true
            line.startsWith("$(", index) -> return true
        }
        index++
    }
    return false
}
