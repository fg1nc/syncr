import java.io.File
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/**
 * `--strip-debug` needs GNU objcopy on Linux. GitHub-hosted images have it;
 * a Debian runner may not. Windows and macOS jlink strip without objcopy.
 */
fun jlinkStripDebugArgs(): List<String> {
    val os = System.getProperty("os.name").lowercase()
    if ("win" in os || "mac" in os) {
        return listOf("--strip-debug")
    }
    return if (commandExists("objcopy")) listOf("--strip-debug") else emptyList()
}

private fun commandExists(name: String): Boolean =
    try {
        ProcessBuilder(name, "--version")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor() == 0
    } catch (_: Exception) {
        false
    }

/** Read the vendor's release file instead of relying on the Gradle daemon's Java. */
private fun jdkRelease(jdk: File): Map<String, String> {
    val properties = Properties()
    jdk.resolve("release").inputStream().use(properties::load)
    return properties.stringPropertyNames().associateWith { properties.getProperty(it).trim('"') }
}

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Tiny deterministic JSON writer; the SBOM needs no additional build dependency. */
private fun json(value: Any?): String = when (value) {
    null -> "null"
    is Number, is Boolean -> value.toString()
    is Map<*, *> -> value.entries.joinToString(",", "{", "}") { json(it.key.toString()) + ":" + json(it.value) }
    is Iterable<*> -> value.joinToString(",", "[", "]") { json(it) }
    else -> buildString {
        append('"')
        value.toString().forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char < ' ') append("\\u%04x".format(char.code)) else append(char)
            }
        }
        append('"')
    }
}

abstract class BundleReleaseRuntime : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val jdk: DirectoryProperty

    @get:Input abstract val expectedVersion: Property<String>
    @get:Input abstract val modules: ListProperty<String>
    @get:Input abstract val platform: Property<String>
    @get:Input abstract val architecture: Property<String>
    @get:OutputDirectory abstract val runtime: DirectoryProperty
    @get:Inject abstract val fs: FileSystemOperations
    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun bundle() {
        val home = jdk.get().asFile
        val release = jdkRelease(home)
        val actual = release.getValue("JAVA_RUNTIME_VERSION").removeSuffix("-LTS")
        require(actual == expectedVersion.get()) {
            "Release runtime must be Temurin ${expectedVersion.get()}; selected ${release["IMPLEMENTOR"]} $actual at $home. " +
                "Select the pinned JDK with -PreleaseJdk=/path/to/jdk."
        }
        require(release["IMPLEMENTOR"] == "Eclipse Adoptium") { "Release runtime must use Eclipse Adoptium Temurin" }
        val jdkOs = when (release.getValue("OS_NAME").lowercase()) {
            "darwin", "macos", "mac os x" -> "macos"
            "windows" -> "windows"
            "linux" -> "linux"
            else -> error("Unsupported JDK OS: ${release["OS_NAME"]}")
        }
        val jdkArch = when (release.getValue("OS_ARCH").lowercase()) {
            "x86_64", "amd64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> error("Unsupported JDK architecture: ${release["OS_ARCH"]}")
        }
        require(jdkOs == platform.get() && jdkArch == architecture.get()) {
            "The release JDK ($jdkOs/$jdkArch) must match the build host (${platform.get()}/${architecture.get()})"
        }
        val output = runtime.get().asFile
        fs.delete { delete(output) }
        val executable = if (platform.get() == "windows") "jlink.exe" else "jlink"
        exec.exec {
            commandLine(
                home.resolve("bin/$executable").absolutePath,
                "--module-path", home.resolve("jmods").absolutePath,
                "--add-modules", modules.get().joinToString(","),
                *jlinkStripDebugArgs().toTypedArray(),
                "--no-man-pages", "--no-header-files", "--compress", "zip-6",
                "--output", output.absolutePath,
            )
        }
        // jlink keeps JAVA_VERSION and MODULES, but drops the exact build and vendor.
        // Preserve those source-JDK fields without replacing the reduced module list.
        output.resolve("release").appendText(
            listOf("IMPLEMENTOR", "IMPLEMENTOR_VERSION", "JAVA_RUNTIME_VERSION", "OS_NAME", "OS_ARCH", "SOURCE", "BUILD_SOURCE")
                .filter(release::containsKey)
                .joinToString("") { "$it=\"${release.getValue(it)}\"\n" },
        )
        // The complete vendor notice is retained in addition to jlink's per-module legal/ tree.
        listOf("LICENSE", "NOTICE").forEach { name ->
            home.resolve(name).takeIf(File::isFile)?.copyTo(output.resolve(name), overwrite = true)
        }
    }
}

abstract class GenerateReleaseMetadata : DefaultTask() {
    @get:Input abstract val releaseVersion: Property<String>
    @get:Input abstract val platform: Property<String>
    @get:Input abstract val architecture: Property<String>
    /** Each record is group:name:version:filename, resolved from the shipping runtime classpath. */
    @get:Input abstract val coordinates: ListProperty<String>
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val jars: ConfigurableFileCollection
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeRelease: RegularFileProperty
    /** gradle/third-party/components.txt, the license of every third-party library. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val thirdParty: RegularFileProperty
    @get:OutputDirectory abstract val content: DirectoryProperty
    @get:OutputFile abstract val sbom: RegularFileProperty

    @TaskAction
    fun generate() {
        val version = releaseVersion.get()
        val root = content.get().asFile
        root.mkdirs()
        root.resolve("VERSION").writeText("$version\n")
        val bin = root.resolve("bin").apply { mkdirs() }
        bin.resolve("syncr").writeText("""
            |#!/bin/sh
            |set -eu
            |APP_HOME=${'$'}(CDPATH= cd -- "${'$'}(dirname -- "${'$'}0")/.." && pwd -P)
            |if [ -n "${'$'}{SYNCR_CONFIG:-}" ]; then
            |    exec "${'$'}APP_HOME/runtime/bin/java" "-Dsyncr.config=${'$'}SYNCR_CONFIG" -cp "${'$'}APP_HOME/lib/*" io.fginc.syncr.cli.SyncrCli "${'$'}@"
            |fi
            |exec "${'$'}APP_HOME/runtime/bin/java" -cp "${'$'}APP_HOME/lib/*" io.fginc.syncr.cli.SyncrCli "${'$'}@"
            |
        """.trimMargin())
        bin.resolve("syncr").setExecutable(true)
        bin.resolve("syncr.bat").writeText("""
            |@echo off
            |setlocal DisableDelayedExpansion
            |set "APP_HOME=%~dp0.."
            |if defined SYNCR_CONFIG goto configured
            |"%APP_HOME%\runtime\bin\java.exe" -cp "%APP_HOME%\lib\*" io.fginc.syncr.cli.SyncrCli %*
            |exit /b %ERRORLEVEL%
            |:configured
            |"%APP_HOME%\runtime\bin\java.exe" "-Dsyncr.config=%SYNCR_CONFIG%" -cp "%APP_HOME%\lib\*" io.fginc.syncr.cli.SyncrCli %*
            |exit /b %ERRORLEVEL%
            |
        """.trimMargin().replace("\n", "\r\n"))
        val byName = jars.files.associateBy(File::getName)
        require(byName.size == jars.files.size) { "Release jars must have unique file names" }
        val thirdPartyLicenses = readThirdPartyComponents(thirdParty.get().asFile)
        val components = coordinates.get().sorted().map { coordinate ->
            val (group, name, componentVersion, filename) = coordinate.split(':', limit = 4)
            val jar = byName.getValue(filename)
            val purl = "pkg:maven/$group/$name@$componentVersion"
            linkedMapOf<String, Any>(
                "type" to "library", "bom-ref" to purl, "group" to group, "name" to name,
                "version" to componentVersion, "purl" to purl,
                // A project library has no line in the table: it is syncr's own.
                "licenses" to listOf(mapOf("expression" to (thirdPartyLicenses["$group:$name"]?.license ?: "Apache-2.0"))),
                "hashes" to listOf(mapOf("alg" to "SHA-256", "content" to sha256(jar))),
                "properties" to listOf(mapOf("name" to "syncr:archive:path", "value" to "lib/$filename")),
            )
        }.toMutableList()
        val runtime = jdkRelease(runtimeRelease.get().asFile.parentFile)
        val runtimeRef = "temurin-runtime"
        components.add(linkedMapOf(
            "type" to "platform", "bom-ref" to runtimeRef, "name" to "Eclipse Temurin Java runtime",
            "version" to runtime.getValue("JAVA_RUNTIME_VERSION"),
            "supplier" to mapOf("name" to "Eclipse Adoptium"),
            "licenses" to listOf(mapOf("expression" to "GPL-2.0-only WITH Classpath-exception-2.0")),
            "properties" to listOf(
                mapOf("name" to "syncr:archive:path", "value" to "runtime/"),
                mapOf("name" to "syncr:runtime:modules", "value" to runtime.getValue("MODULES")),
                mapOf("name" to "syncr:runtime:os", "value" to platform.get()),
                mapOf("name" to "syncr:runtime:architecture", "value" to architecture.get()),
            ),
        ))
        val rootRef = "syncr-distribution"
        val document = linkedMapOf(
            "bomFormat" to "CycloneDX", "specVersion" to "1.6", "version" to 1,
            "metadata" to mapOf("component" to mapOf(
                "type" to "application", "bom-ref" to rootRef, "name" to "syncr", "version" to version,
                "licenses" to listOf(mapOf("license" to mapOf("id" to "Apache-2.0"))),
            )),
            "components" to components,
            "dependencies" to listOf(mapOf("ref" to rootRef, "dependsOn" to components.map { it.getValue("bom-ref") })),
        )
        val bytes = json(document) + "\n"
        root.resolve("SBOM.cdx.json").writeText(bytes)
        sbom.get().asFile.apply { parentFile.mkdirs(); writeText(bytes) }
    }
}

abstract class StageNativeRelease : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val imageDirectory: DirectoryProperty
    @get:Input abstract val imageFileName: Property<String>
    /** License files placed beside the program. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val documents: ConfigurableFileCollection
    @get:OutputDirectory abstract val destination: DirectoryProperty

    @TaskAction
    fun stage() {
        val destDir = destination.get().asFile
        destDir.deleteRecursively()
        destDir.mkdirs()
        val expected = imageFileName.get()
        imageDirectory.get().asFile.listFiles()?.forEach { file ->
            val name = if (file.name == expected) "syncr" else file.name
            val dest = destDir.resolve(name)
            file.copyTo(dest, overwrite = true)
            dest.setExecutable(file.canExecute(), false)
        }
        documents.files.forEach { it.copyTo(destDir.resolve(it.name)) }
        require(destDir.resolve("syncr").isFile) { "native image $expected was not staged" }
    }
}

abstract class GenerateReleaseChecksums : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val artifacts: ConfigurableFileCollection
    @get:OutputFile abstract val manifest: RegularFileProperty

    @TaskAction
    fun generate() {
        manifest.get().asFile.apply {
            parentFile.mkdirs()
            writeText(artifacts.files.sortedBy(File::getName).joinToString("") { "${sha256(it)}  ${it.name}\n" })
        }
    }
}

/**
 * Undoes a user-level install: the install directory with its bundled runtime, and
 * the launcher the install wrote into a directory on the PATH. Synchronised folders,
 * their `.syncr` state and the configuration under `~/.config` are left alone.
 */
abstract class UninstallUserInstall : DefaultTask() {
    /** The install directory, computed exactly as the matching install task computes it. */
    @get:Input abstract val home: Property<String>

    /** The PATH directory the launcher was written into. */
    @get:Input abstract val bin: Property<String>

    /** Launcher and distribution name, `syncr` or `syncr-relay`. */
    @get:Input abstract val launcherName: Property<String>

    @get:Inject abstract val fs: FileSystemOperations

    @TaskAction
    fun uninstall() {
        val name = launcherName.get()
        val appDir = File(home.get())
        if (appDir.isDirectory) {
            // A mistyped -Psyncr.home must never delete a directory this build did not write.
            require(appDir.resolve("bin/$name").exists() || appDir.resolve("bin/$name.bat").exists()) {
                "$appDir has no bin/$name, so it is not a $name install; refusing to delete it"
            }
            fs.delete { delete(appDir) }
            logger.lifecycle("removed {}", appDir)
        } else {
            logger.lifecycle("nothing installed at {}", appDir)
        }
        val binDir = File(bin.get())
        val launchers = listOf(binDir.resolve(name), binDir.resolve("$name.cmd")).filter(File::exists)
        launchers.forEach { launcher ->
            check(launcher.delete()) { "could not remove $launcher" }
            logger.lifecycle("removed {}", launcher)
        }
        if (launchers.isEmpty()) {
            logger.lifecycle("no launcher at {}", binDir.resolve(name))
        }
    }
}
