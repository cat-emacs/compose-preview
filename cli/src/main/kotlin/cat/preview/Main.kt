package cat.preview

import cat.android.project.GradleTooling
import cat.android.project.selectGradleJvm
import cat.android.project.gradleJvmSignature
import cat.android.project.ProjectFailure
import cat.android.project.io.atomicJson
import cat.android.project.io.canonicalJson as canonical
import cat.android.project.io.contentHash
import cat.android.project.io.fileStamp as stamp
import cat.android.project.io.jsonArray as array
import cat.android.project.io.jsonCodec as gson
import cat.android.project.io.jsonHash as hash
import cat.android.project.io.jsonObject as obj
import cat.android.project.io.jsonStrings as strings
import cat.android.project.io.jsonText as text
import cat.android.project.io.readJsonObject as readJson
import cat.android.project.io.symbolicLinkTarget
import cat.android.project.io.walkFiles
import com.google.gson.*
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.system.exitProcess

internal val projectCoreVersion: String by lazy {
    val stream = Engine::class.java.getResourceAsStream("/cat/preview/build-info.properties")
        ?: throw Failure("Missing CLI build information", "setup")
    val properties = java.util.Properties()
    stream.use { properties.load(it) }
    properties.getProperty("projectCoreVersion")?.takeIf { it.isNotBlank() }
        ?: throw Failure("Missing project core version in build information", "setup")
}

internal const val OWNER = "cat-emacs-compose-preview-v1"
internal val versions = mapOf("renderer" to "0.0.1-alpha18", "layoutlib" to "17.1.1", "detector" to "32.5.1")
internal val skipped = setOf(".git", ".gradle", ".idea", "build", "node_modules", "__pycache__")
internal val suffixes = setOf("kt", "kts", "java", "groovy", "xml", "properties", "toml", "gradle", "jar", "aar", "png", "webp", "jpg", "jpeg", "svg", "ttf", "otf", "json")
internal class Failure(
    message: String,
    val kind: String = "error",
    val code: String? = null,
    val details: Map<String, List<String>> = emptyMap(),
) : RuntimeException(message)
internal fun ownedRun(directory: Path): Boolean = try {
    readJson(directory.resolve(".compose-preview-run.json")).text("owner") == OWNER
} catch (_: Exception) { false }
internal fun files(root: Path, excludeOutputs: Boolean): List<Path> = walkFiles(root) {
    excludeOutputs && (it.fileName.toString() in skipped || ownedRun(it))
}
internal fun inputSignature(root: Path, assets: Path): String {
    val relevant = files(root, true).filter { it.extension in suffixes || it.any { p -> p.toString() in setOf("res", "assets", "composeResources") } }
    return hash((relevant + files(assets.resolve("gradle"), false).filter { it.extension == "gradle" }).map { listOf(it.toString(), stamp(it), symbolicLinkTarget(it)) })
}
internal fun artifactSignature(model: JsonObject): String? {
    val buildHome = model.getAsJsonObject("gradleJvm")?.text("javaHome")?.let { Path.of(it) }
    val paths = (model.strings("classPath") + model.strings("projectClassPath") + model.strings("rendererClassPath") + model.strings("rClassJars") +
        listOfNotNull(model.text("resourceApkPath"),buildHome?.resolve("release")?.toString(),
            buildHome?.resolve("bin")?.resolve(if(isWindows) "java.exe" else "java")?.toString())).distinct().sorted()
    if (paths.any { !Files.exists(Path.of(it)) }) return null
    return hash(paths.flatMap { value ->
        val path = Path.of(value)
        (if (Files.isDirectory(path)) files(path, false) else listOf(path)).map { listOf(it.toString(), stamp(it)) }
    })
}

internal fun buildPreviewModel(root: Path, task: String, arguments: List<String>, env: Map<String,String>, timeout: Long, installation: Path? = null) {
    try {
        GradleTooling(installation).use { it.build(root,task,arguments,env,timeout) }
    } catch (error: ProjectFailure) {
        throw Failure(error.message ?: "Project build failed",error.kind)
    }
}

private val projectCoreIdentity: String by lazy {
    val location=Path.of(GradleTooling::class.java.protectionDomain.codeSource.location.toURI())
    contentHash(location)
}
internal fun javaHomeIdentity(home: Path): List<Any?> {
    val directory = home.toRealPath()
    return listOf(directory.toString(),stamp(directory.resolve("release")),
        stamp(directory.resolve("bin").resolve(if(isWindows) "java.exe" else "java")))
}
internal fun buildEnvironment(gradleJavaHome: Path? = null): String = hash(listOf(
    projectCoreIdentity, javaHomeIdentity(Path.of(System.getProperty("java.home"))),
    javaHomeIdentity(gradleJavaHome ?: Path.of(System.getenv("JAVA_HOME") ?: System.getProperty("java.home"))),
    listOf("JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "GRADLE_USER_HOME",
        "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "GRADLE_OPTS").associateWith { System.getenv(it) }
))

// Explicit models carry their own renderer classpath, independent of CLI defaults.
internal fun legacyRenderer(model: JsonObject) = model.strings("rendererClassPath").any {
    Path.of(it).name in setOf("compose-preview-renderer-0.0.1-alpha16.jar", "compose-preview-renderer-0.0.1-alpha17.jar")
}
internal fun launcherSources(model: JsonObject, assets: Path): List<Path> {
    val directory = assets.resolve("renderer")
    return listOf(directory.resolve("ComposePreviewRenderLauncher.java"),
        directory.resolve(if (legacyRenderer(model)) "legacy/RendererApi.java" else "RendererApi.java"))
}

internal fun rendererEnvironment(model: JsonObject, assets: Path): String {
    val executable = Path.of(model.text("javaExecutable")!!).toRealPath()
    val layoutlib = Path.of(model.text("layoutlibPath")!!)
    return hash(listOf(
        launcherSources(model, assets).map { it.readText() },
        executable.toString(), stamp(executable), stamp(executable.parent.parent.resolve("release")),
        files(layoutlib, false).map { listOf(it.toString(), stamp(it)) },
        model.text("fontsPath")?.let { fonts -> files(Path.of(fonts), false).map { listOf(it.toString(), stamp(it)) } }
    ))
}

internal class Options(arguments: List<String>) {
    private val values = mutableMapOf<String, MutableList<String>>()
    val command: String
    val action: String?
    val json: Boolean
    init {
        val args = arguments.filter { it != "--json" }
        json = "--json" in arguments
        command = args.firstOrNull() ?: "help"
        action = if (command == "cache") args.getOrNull(1) else null
        val booleans = setOf("no-build", "reuse", "no-daemon", "clean", "dry-run", "apply", "help", "require-previews")
        val known = booleans + setOf("project", "module", "variant", "gradle-java-home", "model", "file", "method", "preview-id", "out", "overrides", "result-file", "previous-result", "cache-dir", "input-root", "build-root", "module-root", "component", "component-name", "timeout", "build-timeout", "renderer-version", "layoutlib-version", "detector-version", "at-millis", "java-option", "older-than", "keep", "expect-ids")
        var index = if (command == "cache") 2 else 1
        while (index < args.size) {
            val argument = args[index++]
            if (!argument.startsWith("--")) throw Failure("Unexpected argument: $argument", "input")
            val parts = argument.removePrefix("--").split("=", limit=2)
            val key = parts[0]
            if (key !in known) throw Failure("Unknown option --$key", "input")
            val value = if (key in booleans) "true" else parts.getOrNull(1) ?: args.getOrNull(index++) ?: throw Failure("Missing --$key value", "input")
            values.getOrPut(key) { mutableListOf() }.add(value)
        }
    }
    val animationTimes: List<Long> = parseAnimationTimes()
    private fun parseAnimationTimes(): List<Long> {
        if (all("at-millis").isEmpty()) return emptyList()
        if (command != "render") throw Failure("--at-millis requires render", "input")
        val times = all("at-millis").flatMap { it.split(',') }.map { value ->
            value.trim().toLongOrNull()?.takeIf { it in 0L..3_600_000L }
                ?: throw Failure("--at-millis expects integer milliseconds in 0..3600000", "input")
        }.distinct().sorted()
        if (times.size > 60) throw Failure("--at-millis accepts at most 60 distinct timestamps", "input")
        return times
    }
    fun get(key: String, default: String? = null): String? = values[key]?.lastOrNull() ?: default
    fun all(key: String): List<String> = values[key].orEmpty()
    fun flag(key: String): Boolean = key in values
    fun seconds(key: String, default: Long): Long = (get(key)?.toLongOrNull() ?: if (get(key) == null) default else throw Failure("Invalid --$key", "input")).also {
        if (it <= 0) throw Failure("--$key must be positive", "input")
    }
    fun path(key: String): Path? = get(key)?.let { Path.of(it).toAbsolutePath().normalize() }
    fun version(key: String) = get("$key-version", versions.getValue(key))!!
}

internal class Processes {
    @Volatile private var current: Process? = null
    private val shutdown = Thread({ cancel() }, "preview-owned-process-cleanup")
    init { Runtime.getRuntime().addShutdownHook(shutdown) }
    @Synchronized fun cancel() {
        current?.let { process ->
            val descendants = process.descendants().filter { child ->
                val command = child.info().commandLine().orElse("")
                !command.contains("GradleDaemon") && !command.contains("KotlinCompileDaemon")
            }.toList()
            descendants.asReversed().forEach { it.destroy() }
            process.destroy()
            process.waitFor(2, TimeUnit.SECONDS)
            descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
            if (process.isAlive) process.destroyForcibly()
        }
        current = null
    }
    fun close() { cancel(); Runtime.getRuntime().removeShutdownHook(shutdown) }
    fun run(command: List<String>, cwd: Path? = null, env: Map<String,String> = emptyMap(), timeout: Long = 300, allowed: Set<Int> = setOf(0)): Int {
        System.err.println("$ " + command.joinToString(" "))
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        // Drain all child output to stderr; stdout is exclusively the CLI protocol.
        if (cwd != null) builder.directory(cwd.toFile())
        builder.environment().putAll(env)
        val process = builder.start()
        current = process
        val drain = Thread({ process.inputStream.use { it.copyTo(System.err) } }, "preview-child-output").also { it.isDaemon=true; it.start() }
        try {
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                cancel()
                throw Failure("Process timed out", "timeout")
            }
            val status = process.exitValue()
            if (status !in allowed) throw Failure("Process exited with status $status", "process")
            return status
        } finally { drain.join(1000); current = null }
    }
}

internal fun <T> locked(directory: Path, timeout: Long = 60, body: () -> T): T {
    Files.createDirectories(directory)
    FileChannel.open(directory.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
        var acquired: java.nio.channels.FileLock? = null
        while (acquired == null) {
            acquired = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
            if (acquired == null) {
                if (System.nanoTime() > deadline) throw Failure("Preview cache is busy", "busy")
                Thread.sleep(50)
            }
        }
        acquired.use { return body() }
    }
}

internal class Engine(val options: Options, val assets: Path, val processes: Processes) {
    private fun <T> timed(phase: String, body: () -> T): T {
        val start = System.nanoTime()
        try { return body() }
        finally { System.err.println("preview-timing: phase=$phase elapsed-ms=${(System.nanoTime()-start)/1_000_000}") }
    }
    private fun decision(stage: String, reason: String) {
        System.err.println("preview-cache: stage=$stage reason=$reason")
    }
    val cache: Path = (options.path("cache-dir") ?: System.getenv("COMPOSE_PREVIEW_CACHE_DIR")?.let { Path.of(it) }
        ?: Path.of(System.getenv("XDG_CACHE_HOME") ?: Path.of(System.getProperty("user.home"), ".cache").toString(), "compose-preview")).toAbsolutePath().normalize()
    fun target(): PreviewTarget {
        val root = options.path("project") ?: Path.of("").toAbsolutePath().normalize()
        val wrapper = root.resolve(if (isWindows) "gradlew.bat" else "gradlew")
        if (!Files.isRegularFile(wrapper)) throw Failure("No Gradle wrapper under $root", "input")
        var module = options.get("module")
        if (module == null) {
            val source = options.path("file") ?: throw Failure("Specify --module or --file; modules are not guessed", "input")
            if (!source.startsWith(root)) throw Failure("Source outside project", "input")
            var directory = source.parent
            while (directory != root && !directory.resolve("build.gradle").exists() && !directory.resolve("build.gradle.kts").exists()) directory = directory.parent
            module = ":" + root.relativize(directory).joinToString(":")
        }
        val buildRoot=options.path("build-root") ?: root
        if (!Files.isDirectory(buildRoot)) throw Failure("Owning build root does not exist: $buildRoot", "input")
        if (options.get("module") == null && buildRoot != root)
            throw Failure("Specify --module when --build-root differs from --project", "input")
        val variant=options.get("variant", "debug")!!
        return PreviewTarget(root,buildRoot,module,variant,
            options.get("component", "main")!!,options.get("component-name",variant)!!,options.path("module-root"),
            options.all("input-root").map { Path.of(it).toAbsolutePath().normalize() }.distinct().sorted())
    }
    fun gradleJavaHome(): Path? = options.path("gradle-java-home")?.let { home ->
        if (!home.resolve("bin").resolve(if(isWindows) "java.exe" else "java").isRegularFile() || !home.resolve("release").isRegularFile())
            throw Failure("--gradle-java-home must name a JDK home: $home", "input")
        home.toRealPath()
    }
    fun jvmSelection() = selectGradleJvm(options.path("project") ?: Path.of(".").toAbsolutePath(),gradleJavaHome())
    private fun environment(root: Path): String = hash(listOf(buildEnvironment(gradleJavaHome()),
        gradleJvmSignature(root,gradleJavaHome())))
    fun validate(model: JsonObject): JsonObject {
        for (key in listOf("projectRoot", "moduleRoot", "modulePath", "variant", "namespace", "javaExecutable", "layoutlibPath"))
            if (model.text(key) == null) throw Failure("Model missing $key", "model")
        for (key in listOf("rendererClassPath", "classPath", "projectClassPath", "rClassJars", "previews"))
            if (!model.has(key) || !model[key].isJsonArray) throw Failure("Invalid model $key", "model")
        PreviewTarget.fromModel(model)
        return model
    }
    data class Compiled(val path: Path, val model: JsonObject, val inputs: String, val reused: Boolean)
    private fun snapshot(path: Path, model: JsonObject, signature: String, reused: Boolean): Compiled {
        val immutable = path.parent.resolve("model-${hash(model).take(24)}.json")
        atomicJson(immutable, model)
        val saved = readJson(path.parent.resolve("model.receipt.json"))
        atomicJson(immutable.resolveSibling(immutable.nameWithoutExtension + ".receipt.json"), saved)
        return Compiled(immutable, model, signature, reused)
    }
    fun prepare(): Compiled {
        options.path("model")?.let { path ->
            val model = validate(readJson(path))
            val receipt = path.resolveSibling(path.nameWithoutExtension + ".receipt.json")
            if (!receipt.exists()) throw Failure("Model has no CLI validation receipt", "stale-model")
            val saved = readJson(receipt)
            val target=PreviewTarget.fromModel(model)
            val expected=target.copy(projectRoot=options.path("project") ?: target.projectRoot,
                buildRoot=options.path("build-root") ?: target.buildRoot,
                modulePath=options.get("module") ?: target.modulePath,
                variant=options.get("variant") ?: target.variant,
                component=options.get("component") ?: target.component,
                componentName=options.get("component-name") ?: target.componentName,
                moduleRoot=options.path("module-root") ?: target.moduleRoot,
                inputRoots=if(options.all("input-root").isEmpty()) target.inputRoots else
                    options.all("input-root").map { Path.of(it).toAbsolutePath().normalize() }.distinct().sorted())
            expected.verify(model)
            val signature = targetInputs(target, assets)
            val artifacts = artifactSignature(model)
            if (artifacts == null || saved.text("environment") != environment(target.buildRoot) || saved.text("modelHash") != hash(model) || saved.text("inputs") != signature || saved.text("artifacts") != artifacts) {
                decision("model","explicit-model-stale")
                throw Failure("Compiled model is out of date", "stale-model")
            }
            decision("model","explicit-model-fresh")
            return Compiled(path, model, signature, true)
        }
        val target = target()
        val root=target.projectRoot
        val wrapper=root.resolve(if (isWindows) "gradlew.bat" else "gradlew")
        val module=target.modulePath
        val variant=target.variant
        val identity = obj("target" to target.json(),
            "renderer" to options.version("renderer"), "layoutlib" to options.version("layoutlib"), "detector" to options.version("detector"))
        val directory = cache.resolve("models").resolve(hash(identity))
        return locked(directory, options.seconds("timeout",300)) {
            val path = directory.resolve("model.json")
            val receipt = directory.resolve("model.receipt.json")
            val before = targetInputs(target, assets)
            val environmentBefore = environment(target.buildRoot)
            var reason = if (path.exists() && receipt.exists()) "refresh-requested" else "model-or-receipt-missing"
            if (path.exists() && receipt.exists()) {
                try {
                    val model = validate(readJson(path))
                    target.verify(model)
                    val saved = readJson(receipt)
                    val artifact = artifactSignature(model)
                    val mismatches = listOfNotNull(
                        if (artifact == null) "artifacts-missing" else null,
                        if (saved["identity"] != identity) "target-or-tool-versions" else null,
                        if (saved.text("environment") != environment(target.buildRoot)) "build-environment" else null,
                        if (saved.text("modelHash") != hash(model)) "model-content" else null,
                        if (saved.text("inputs") != before) "source-or-build-inputs" else null,
                        if (artifact != null && saved.text("artifacts") != artifact) "compiled-artifacts" else null)
                    if (mismatches.isNotEmpty()) reason = mismatches.joinToString(",")
                    else if ((options.flag("reuse") || options.flag("no-build")) && !options.flag("clean")) {
                        decision("model","fresh-model-hit")
                        return@locked snapshot(path, model, before, true)
                    }
                } catch (_: Exception) { reason = "invalid-model-or-target" }
            }
            if (options.flag("clean")) reason = "clean-requested"
            decision("model",reason)
            if (options.flag("no-build")) throw Failure("No fresh compiled model; save sources and refresh first", "stale-model")
            Files.deleteIfExists(receipt)
            val buildJava = gradleJavaHome()
            val jvm = selectGradleJvm(target.buildRoot,buildJava)
            val env = (jvm.javaHome?.let { mapOf("JAVA_HOME" to it) } ?: emptyMap()) +
                mapOf("COMPOSE_PREVIEW_RENDER_JAVA_HOME" to System.getProperty("java.home"),
                "COMPOSE_PREVIEW_MODULE_PATH" to module, "COMPOSE_PREVIEW_VARIANT" to variant,
                "COMPOSE_PREVIEW_PROJECT_ROOT" to root.toString(), "COMPOSE_PREVIEW_BUILD_ROOT" to target.buildRoot.toString(),
                "COMPOSE_PREVIEW_COMPONENT" to target.component, "COMPOSE_PREVIEW_COMPONENT_NAME" to target.componentName,
                "COMPOSE_PREVIEW_MODEL_FILE" to path.toString(), "COMPOSE_PREVIEW_ADAPTER_DIRECTORY" to assets.resolve("gradle/adapters").toString(),
                "COMPOSE_PREVIEW_RENDERER_VERSION" to options.version("renderer"), "COMPOSE_PREVIEW_LAYOUTLIB_VERSION" to options.version("layoutlib"),
                "COMPOSE_PREVIEW_DETECTOR_VERSION" to options.version("detector"))
            val task = (if (module == ":") "" else module) + ":composePreviewModel"
            val command = mutableListOf(wrapper.toString(), task, "--project-dir", target.buildRoot.toString(), "--init-script", assets.resolve("gradle/preview.init.gradle").toString(), "--console=plain",
                if (options.flag("no-daemon")) "--no-daemon" else "--daemon")
            command.addAll(jvm.arguments())
            if (options.flag("clean")) command.addAll(listOf("--no-build-cache", "--no-parallel"))
            timed("gradle-build") {
                if (options.flag("no-daemon")) {
                    // Tooling API always uses a daemon; preserve the explicit one-shot policy.
                    processes.run(command, root, env, options.seconds("build-timeout",600))
                } else {
                    val arguments = listOf("--project-dir", target.buildRoot.toString(), "--init-script", assets.resolve("gradle/preview.init.gradle").toString(), "--console=plain") +
                        if (options.flag("clean")) listOf("--no-build-cache", "--no-parallel") else emptyList()
                    buildPreviewModel(root,task,arguments + jvm.arguments(),env - "JAVA_HOME" +
                        (buildJava?.let { mapOf("JAVA_HOME" to it.toString()) } ?: emptyMap()),options.seconds("build-timeout",600))
                }
            }
            val model = validate(readJson(path))
            model.add("inputRoots",gson.toJsonTree(target.inputRoots.map { it.toString() }))
            target.verify(model)
            atomicJson(path,model)
            val after = targetInputs(target, assets)
            if (before != after || environmentBefore != environment(target.buildRoot)) throw Failure("Inputs or JVM policy changed while building; retry", "stale-model")
            val artifact = artifactSignature(model) ?: throw Failure("Missing compiled artifacts", "model")
            atomicJson(receipt, obj("identity" to identity, "environment" to environmentBefore, "modelHash" to hash(model), "inputs" to after, "artifacts" to artifact))
            snapshot(path, model, after, false)
        }
    }
    fun compileLauncher(model: JsonObject): Path {
        val sources = launcherSources(model, assets)
        val key = hash(listOf(sources.map { it.readText() }, 21, javaHomeIdentity(Path.of(model.text("javaExecutable")!!).parent.parent), model.strings("rendererClassPath").map { listOf(it, stamp(Path.of(it))) }))
        val directory = cache.resolve("launchers").resolve(key)
        locked(directory) {
            if (sources.any { !directory.resolve(it.nameWithoutExtension + ".class").isRegularFile() }) {
                val javac = Path.of(model.text("javaExecutable")!!).parent.resolve(if (isWindows) "javac.exe" else "javac")
                processes.run(listOf(javac.toString(), "-nowarn", "--release", "21", "-cp", model.strings("rendererClassPath").joinToString(File.pathSeparator), "-d", directory.toString()) + sources.map { it.toString() }, timeout=options.seconds("build-timeout",600))
            }
        }
        return directory
    }
    fun render(): Pair<JsonObject,Int> {
        val atMillis = options.animationTimes
        val compiled = timed("prepare-model") { prepare() }
        val model = compiled.model
        if (atMillis.isNotEmpty() && legacyRenderer(model))
            throw Failure("--at-millis requires renderer alpha18; rebuild with the default renderer", "unsupported")
        val environmentBefore = environment(PreviewTarget.fromModel(model).buildRoot)
        val previews = timed("declaration-selection") { declarations(model, options.path("file"), options.get("method")) }
        val overrides = options.path("overrides")?.let { readJson(it) } ?: JsonObject()
        val previewIds = discoveredPreviewIds(previews, options.get("preview-id"))
        val previewCheck = previewContract(options, previewIds)
        val compiledArtifacts = artifactSignature(model)
            ?: throw Failure("Compiled artifacts disappeared before render", "stale-model")
        val backend = rendererEnvironment(model, assets)
        val requestIdentity = hash(listOf(model, compiled.inputs, compiledArtifacts, backend,
            previews, overrides, options.get("preview-id"), options.all("java-option"), atMillis))
        // Static image reuse does not validate all frames and the manifest.
        if (atMillis.isEmpty() && options.flag("reuse") && !options.flag("clean")) {
            options.path("previous-result")?.let { previous ->
                try {
                    val old = readJson(previous)
                    val oldOutput = Path.of(old.text("outputDirectory")!!).toAbsolutePath().normalize()
                    val marker = readJson(oldOutput.resolve(".compose-preview-run.json"))
                    if (oldOutput.startsWith(cache.resolve("runs")) && marker.text("owner") == OWNER &&
                        old.text("status") == "ready" && old.text("requestIdentity") == requestIdentity &&
                        old.getAsJsonObject("target") == PreviewTarget.fromModel(model).json() &&
                        old.array("results").all { row ->
                            row.asJsonObject.text("imagePath")?.takeIf { it.isNotEmpty() }?.let { image ->
                                val path=Path.of(image).normalize()
                                path.startsWith(oldOutput) && path.isRegularFile()
                            } ?: true
                        }) {
                        decision("images","fresh-image-hit")
                        old.addProperty("reusedImages",true)
                        old.addProperty("reusedModel",compiled.reused)
                        if (previewCheck != null) old.add("previewCheck", previewCheck)
                        return old to 0
                    }
                } catch (_: Exception) { /* A bad UI image reference is never authoritative. */ }
            }
        }
        decision("images",when {
            atMillis.isNotEmpty() -> "animation-requested"
            options.flag("clean") -> "clean-requested"
            !options.flag("reuse") -> "refresh-requested"
            options.path("previous-result") == null -> "previous-result-missing"
            else -> "request-backend-or-image-mismatch"
        })
        val directory = options.path("out") ?: cache.resolve("runs").resolve(UUID.randomUUID().toString())
        Files.createDirectories(directory)
        return locked(directory) {
            if (Files.list(directory).use { stream -> stream.anyMatch { it.fileName.toString() != ".lock" } })
                throw Failure("Output directory must be empty", "input")
            atomicJson(directory.resolve(".compose-preview-run.json"), obj("owner" to OWNER, "created" to Instant.now().epochSecond))
            val (settings, details) = settings(model, previews, directory, overrides, options.get("preview-id"))
            if (atMillis.isNotEmpty()) settings.add("atMillis", gson.toJsonTree(atMillis))
            val settingsPath = directory.resolve("settings.json")
            atomicJson(settingsPath, settings)
            val beforeArtifacts = compiledArtifacts
            var status = 0
            var rows = JsonArray()
            var global: String? = null
            if (settings.array("screenshots").size() > 0) {
                val launcher = timed("launcher-prepare") { compileLauncher(model) }
                val javaOptions = options.all("java-option").ifEmpty { listOf("-Xmx1536m") }
                status = timed("renderer-process") { processes.run(listOf(model.text("javaExecutable")!!) + javaOptions + listOf("-Dlayoutlib.thread.profile.timeoutms=10000", "-cp",
                    (listOf(launcher.toString()) + model.strings("rendererClassPath")).joinToString(File.pathSeparator), "ComposePreviewRenderLauncher", settingsPath.toString()),
                    Path.of(model.text("projectRoot")!!), timeout=options.seconds("timeout",300), allowed=setOf(0,1)) }
                val rendered = readJson(directory.resolve("renderer-results.json"))
                rows = rendered.array("screenshotResults")
                global = rendered.text("globalError")
            }
            val stale = timed("final-freshness") {
                compiled.inputs != targetInputs(PreviewTarget.fromModel(model), assets) ||
                environmentBefore != environment(PreviewTarget.fromModel(model).buildRoot) ||
                    beforeArtifacts != artifactSignature(model) || backend != rendererEnvironment(model, assets)
            }
            rows.forEach { element ->
                val row = element.asJsonObject
                validateOutputs(directory, row, atMillis)
                if (row.has("error")) status = 1
                details[row.text("previewId")]?.entrySet()?.forEach { (key,value) -> row.add(key,value) }
            }
            val result = obj("schemaVersion" to 1, "status" to if (global != null) "failed" else if (stale) "stale" else if (status != 0) "partial" else "ready",
                "target" to PreviewTarget.fromModel(model).json(), "gradleJvm" to model.get("gradleJvm"),
                "previewManifestPlaceholders" to model.get("previewManifestPlaceholders"),
                "gradleJvmSelection" to selectGradleJvm(PreviewTarget.fromModel(model).buildRoot,gradleJavaHome()),
                "modelPath" to compiled.path.toString(), "outputDirectory" to directory.toString(), "reusedModel" to compiled.reused,
                "requestIdentity" to requestIdentity, "reusedImages" to false,
                "stale" to stale, "declarations" to previews, "results" to rows, "globalError" to global)
            if (previewCheck != null) result.add("previewCheck", previewCheck)
            atomicJson(directory.resolve("result.json"), result)
            options.path("result-file")?.let { atomicJson(it,result) }
            result to if (global != null) 2 else if (status != 0 || stale) 1 else 0
        }
    }
    fun prune(): JsonObject {
        if (options.action != "prune") throw Failure("Use cache prune", "input")
        if (options.flag("dry-run") && options.flag("apply")) throw Failure("Choose --dry-run or --apply, not both", "input")
        val root = cache.resolve("runs")
        val keep = options.all("keep").map { Path.of(it).toAbsolutePath().normalize() }.toSet()
        val age = options.get("older-than", "86400")!!.toLongOrNull()?.takeIf { it >= 0 } ?: throw Failure("Invalid age", "input")
        val paths = mutableListOf<String>()
        if (root.exists()) Files.list(root).use { stream -> stream.sorted().forEach { directory ->
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory) || directory.toAbsolutePath().normalize() in keep) return@forEach
            try {
                locked(directory, 1) {
                    val marker = readJson(directory.resolve(".compose-preview-run.json"))
                    if (marker.text("owner") == OWNER && Instant.now().epochSecond - marker["created"].asLong >= age) {
                        paths.add(directory.toString())
                        if (options.flag("apply")) {
                            // Keep .lock until after the lock is released (Windows also permits this).
                            files(directory,false).filter { it.fileName.toString() != ".lock" }.forEach { Files.delete(it) }
                            Files.walk(directory).use { entries -> entries.sorted(Comparator.reverseOrder()).filter { it != directory && Files.isDirectory(it) }.forEach { Files.delete(it) } }
                        }
                    }
                }
                if (options.flag("apply") && directory.toString() in paths) { Files.deleteIfExists(directory.resolve(".lock")); Files.delete(directory) }
            } catch (_: Exception) { /* Never prune active, unowned, or malformed runs. */ }
        } }
        return obj("schemaVersion" to 1, "status" to "ready", "dryRun" to !options.flag("apply"), "paths" to paths)
    }
}

// A missing file is a card failure. Never expose a path outside this run.
internal fun validateOutputs(directory: Path, row: JsonObject, atMillis: List<Long>) {
    fun resolve(owner: JsonObject, key: String): Path? {
        val raw = owner.text(key)?.takeIf { it.isNotBlank() } ?: return null
        val path = directory.resolve(raw).normalize()
        if (!path.startsWith(directory) || (path.exists() && !path.toRealPath().startsWith(directory.toRealPath())))
            throw Failure("Renderer output escapes output directory", "protocol")
        owner.addProperty(key, path.toString())
        return path.takeIf { it.isRegularFile() && it.fileSize() > 0 }
    }
    val png = resolve(row, "imagePath")
    if (png == null && !row.has("error")) row.add("error", obj("message" to "Renderer did not produce a PNG"))
    if (atMillis.isEmpty()) return
    val animation = row.getAsJsonObject("animation")
    val manifest = animation?.let { resolve(it, "manifestPath") }
    val frames = animation?.array("frames")?.map { it.asJsonObject }.orEmpty()
    val images = frames.mapNotNull { resolve(it, "imagePath") }
    if (manifest == null || images.distinct().size != atMillis.size ||
        frames.map { it.get("timeMillis")?.asLong } != atMillis) {
        row.remove("animation")
        if (!row.has("error")) row.add("error", obj("message" to "Renderer did not produce all requested animation frames and manifest"))
    }
}

internal fun previewId(preview: JsonObject, annotation: JsonObject, index: Int) = preview.text("methodFQN")!! + "_" + hash(listOf(preview.text("methodFQN"), preview.array("methodParams"), preview.get("previewWrapperFQN"), annotation, index)).take(20)
internal fun discoveredPreviewIds(previews: List<JsonObject>, selected: String? = null): List<String> {
    val ids = previews.flatMap { preview ->
        preview.array("annotations").mapIndexedNotNull { index, value ->
            val annotation = if (value.isJsonNull) JsonObject() else value.asJsonObject
            val id = previewId(preview, annotation, index)
            if (selected == null || selected == id) id else null
        }
    }.distinct().sorted()
    if (selected != null && ids.isEmpty()) throw Failure("Unknown Preview ID", "input")
    return ids
}
internal fun expectedPreviewIds(options: Options): Set<String>? {
    val specs = options.all("expect-ids")
    if (specs.isEmpty()) return null
    val ids = specs.flatMap { spec ->
        if (spec.startsWith("@")) {
            val path = Path.of(spec.removePrefix("@")).toAbsolutePath().normalize()
            if (!Files.isRegularFile(path)) throw Failure("Expected preview ID file does not exist: $path", "input")
            Files.readAllLines(path).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        } else spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
    if (ids.isEmpty()) throw Failure("--expect-ids did not contain any preview IDs", "input")
    return ids.toSet()
}
internal fun previewContract(options: Options, actualIds: List<String>): JsonObject? {
    val expected = expectedPreviewIds(options)
    if (expected == null && !options.flag("require-previews")) return null
    val actual = actualIds.distinct().sorted()
    if (expected != null) {
        val actualSet = actual.toSet()
        val missing = expected.minus(actualSet).sorted()
        val unexpected = actualSet.minus(expected).sorted()
        if (missing.isNotEmpty() || unexpected.isNotEmpty()) throw Failure(
            "Preview IDs do not match the expected set",
            "preview-check",
            "preview-set-mismatch",
            mapOf("actualIds" to actual, "missingIds" to missing, "unexpectedIds" to unexpected))
    } else if (actual.isEmpty()) throw Failure(
        "No previews matched the request",
        "preview-check",
        "no-previews",
        mapOf("actualIds" to emptyList(), "missingIds" to emptyList(), "unexpectedIds" to emptyList()))
    return obj("code" to "ok", "actualIds" to actual)
}
internal fun baseline(annotation: JsonObject): JsonObject = obj(*listOf("device", "widthDp", "heightDp", "showSystemUi").map { it to annotation.get(it) }.toTypedArray())
internal fun declarations(model: JsonObject, file: Path?, method: String?): List<JsonObject> {
    val pkg = file?.readText()?.let { Regex("(?m)^\\s*package\\s+([\\w.]+)").find(it)?.groupValues?.get(1) }
    return model.array("previews").map { it.asJsonObject }.filter { preview ->
        val fqn = preview.text("methodFQN")!!
        (method == null || fqn == method) && (file == null || ((pkg == null || fqn.startsWith("$pkg.")) &&
            (preview.text("sourceFile")?.let { it == file.fileName.toString() } ?: fqn.substringBeforeLast('.').endsWith(file.nameWithoutExtension + "Kt"))))
    }
}
internal fun settings(model: JsonObject, previews: List<JsonObject>, output: Path, overrides: JsonObject, selected: String? = null): Pair<JsonObject,Map<String,JsonObject>> {
    val screenshots = JsonArray()
    val details = mutableMapOf<String,JsonObject>()
    previews.forEach { preview -> preview.array("annotations").forEachIndexed { index, value ->
        val annotation = if (value.isJsonNull) JsonObject() else value.asJsonObject
        val id = previewId(preview,annotation,index)
        if (selected != null && selected != id) return@forEachIndexed
        val effective = annotation.deepCopy()
        val override = overrides.getAsJsonObject(id)
        if (override != null && canonical(override.get("baseline")) == canonical(baseline(annotation))) {
            val values = override.getAsJsonObject("values") ?: throw Failure("Override values must be an object", "input")
            values.entrySet().forEach { (key,item) ->
                if (key !in setOf("device", "widthDp", "heightDp", "showSystemUi")) throw Failure("Invalid override $key", "input")
                when (key) {
                    "device" -> if (!item.isJsonPrimitive || !item.asJsonPrimitive.isString || !Regex("(?:id:|spec:).+").matches(item.asString)) throw Failure("Invalid device override", "input")
                    "widthDp", "heightDp" -> if (!item.isJsonPrimitive || !Regex("-?\\d+").matches(item.asString) || (item.asInt != -1 && item.asInt !in 1..10000)) throw Failure("Invalid dimension override", "input")
                    "showSystemUi" -> if (!item.isJsonPrimitive || !(item.asJsonPrimitive.isBoolean || item.asString in setOf("true","false"))) throw Failure("Invalid decoration override", "input")
                }
                effective.add(key,item)
            }
        }
        screenshots.add(obj("previewType" to "COMPOSE", "methodFQN" to preview.text("methodFQN"), "previewId" to id,
            "methodParams" to preview.array("methodParams"), "previewParams" to effective,
            "previewWrapperFqn" to preview.text("previewWrapperFQN")))
        details[id] = obj("configuration" to baseline(annotation), "previewName" to annotation.get("name"), "group" to annotation.get("group"),
            "sourceFile" to preview.text("sourceFile"), "parameterName" to preview.array("parameterNames").firstOrNull { it.isJsonPrimitive && it.asJsonPrimitive.isString })
    } }
    if (selected != null && screenshots.isEmpty) throw Failure("Unknown Preview ID", "input")
    return obj(*listOf("layoutlibPath", "fontsPath", "classPath", "projectClassPath", "rClassJars", "namespace", "resourceApkPath").map { it to model.get(it) }.toTypedArray()).also {
        it.addProperty("outputFolder",output.toString()); it.addProperty("metaDataFolder",output.resolve("metadata").toString())
        it.addProperty("resultsFilePath",output.resolve("renderer-results.json").toString()); it.add("screenshots",screenshots); it.add("resourceDirs",JsonArray())
    } to details
}
internal val isWindows = System.getProperty("os.name").startsWith("Windows")
private fun assets(): Path {
    System.getProperty("compose.preview.home")?.let { return Path.of(it).toAbsolutePath().normalize() }
    val jar = Path.of(Engine::class.java.protectionDomain.codeSource.location.toURI())
    val home = jar.parent?.parent
    if (home != null && home.resolve("gradle/preview.init.gradle").exists()) return home
    throw Failure("Cannot locate bundled Gradle/renderer assets", "setup")
}
private val help = """compose-preview — Android Studio project-level Preview CLI (JDK 21+)
Usage: compose-preview <command> [options] [--json]
  doctor                      Check runtime and installed resources (no auth)
  list --project DIR --module :app [--variant debug] [--file FILE]
  render --project DIR --module :app --file FILE [--out EMPTY_DIR]
  render --model MODEL --no-build --file FILE
  cache prune [--dry-run | --apply] [--older-than SECONDS] [--keep RUN]
Build JDK: --gradle-java-home DIR (optional; renderer uses the CLI JDK 21+)
Target options: --build-root DIR --module-root DIR --component main --component-name VARIANT
Input options: --input-root DIR (repeat for dependency builds; always extends baseline roots)
Model options: --reuse --no-build --no-daemon --clean --cache-dir DIR
Render options: --preview-id ID --overrides JSON --method FQN --result-file FILE
               --at-millis 0,150,300 (animation frames, up to 60 timestamps)
               --timeout SECONDS --build-timeout SECONDS --java-option=-Xmx1536m
Preview checks: --require-previews --expect-ids id1,id2 --expect-ids @ids.txt
stdout is one schemaVersion=1 JSON object with --json; build/render logs use stderr.
Exit codes: 0 success, including zero previews unless a preview check is enabled;
            1 partial/stale/preview-check, 2 global/input error; signals cancel owned work.
"""
fun main(arguments: Array<String>) {
    if (arguments.isEmpty() || arguments.any { it in setOf("--help", "-h") }) { println(help); return }
    var options: Options? = null
    var code = 0
    var processes: Processes? = null
    val result = try {
        options = Options(arguments.toList())
        processes = Processes()
        val home = assets()
        val engine = Engine(options,home,processes)
        when (options.command) {
            "doctor" -> {
                val java = Path.of(System.getProperty("java.home"),"bin",if(isWindows) "java.exe" else "java")
                val resources = listOf("gradle/preview.init.gradle", "gradle/adapters/agp-kmp.init.gradle",
                    "renderer/ComposePreviewRenderLauncher.java", "renderer/RendererApi.java", "renderer/legacy/RendererApi.java")
                    .all { home.resolve(it).isRegularFile() }
                if (!resources) code=2
                obj("schemaVersion" to 1,"status" to if(resources) "ready" else "missing-setup","java" to java.toString(),"javaVersion" to System.getProperty("java.version"),
                    "resources" to resources,"minimumJavaVersion" to 21,
                    "rendererJavaHome" to System.getProperty("java.home"),
                    "gradleJvmSelection" to engine.jvmSelection(), "gradleJvmActual" to "not-probed",
                    "gradleJavaHome" to engine.jvmSelection().javaHome,
                    "gradleJavaSource" to engine.jvmSelection().source,
                    "sdk" to (System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME")),
                    "versions" to versions.mapValues { options.version(it.key) },"authRequired" to false,
                    "capabilities" to obj("componentTree" to false,"inflateOnly" to false,
                        "warmRenderer" to false,"staticCallbacks" to (options.version("renderer") in setOf("0.0.1-alpha17", "0.0.1-alpha18")),
                        "animationFrames" to (options.version("renderer") == "0.0.1-alpha18"),"projectSync" to false,
                        "projectBackend" to "android-project-core", "projectCoreVersion" to projectCoreVersion,
                        "backend" to "studio-launcher"))
            }
            "list" -> {
                val compiled = engine.prepare()
                val rows = declarations(compiled.model, options.path("file"), options.get("method"))
                val previews = rows.flatMap { p -> p.array("annotations").mapIndexed { i,a ->
                    val annotation = if(a.isJsonNull) JsonObject() else a.asJsonObject
                    obj("previewId" to previewId(p,annotation,i),"methodFQN" to p.text("methodFQN"),"annotation" to annotation,"configuration" to baseline(annotation))
                } }
                val previewIds = previews.map { it.text("previewId")!! }
                val previewCheck = previewContract(options, previewIds)
                val listed = obj("schemaVersion" to 1,"status" to "ready","modelPath" to compiled.path.toString(),"reusedModel" to compiled.reused,"gradleJvm" to compiled.model.get("gradleJvm"),
                    "previewManifestPlaceholders" to compiled.model.get("previewManifestPlaceholders"),
                    "gradleJvmSelection" to selectGradleJvm(PreviewTarget.fromModel(compiled.model).buildRoot,engine.gradleJavaHome()),
                    "declarations" to rows,"previews" to previews)
                if (previewCheck != null) listed.add("previewCheck", previewCheck)
                listed
            }
            "render" -> engine.render().let { code=it.second; it.first }
            "cache" -> engine.prune()
            else -> throw Failure("Unknown command ${options.command}","input")
        }
    } catch (error: Exception) {
        val failure = error as? Failure
        code = if (failure?.kind == "preview-check") 1 else 2
        val fields = mutableListOf<Pair<String, Any?>>(
            "kind" to (failure?.kind ?: (error as? ProjectFailure)?.kind ?: "error"),
            "message" to (error.message ?: error.javaClass.simpleName))
        failure?.code?.let { fields += "code" to it }
        failure?.details?.forEach { (key, values) -> fields += key to values }
        obj("schemaVersion" to 1,"status" to "failed","error" to obj(*fields.toTypedArray()))
    } finally { processes?.close() }
    val emitted = try {
        options?.path("result-file")?.let { atomicJson(it,result) }
        result
    } catch (error: Exception) {
        code=2
        obj("schemaVersion" to 1,"status" to "failed","error" to obj("kind" to "output","message" to error.message))
    }
    println(if(arguments.contains("--json")) gson.toJson(emitted) else GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(emitted))
    exitProcess(code)
}
