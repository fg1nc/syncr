import java.nio.file.Files
import java.util.zip.ZipFile
import javax.lang.model.SourceVersion
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar

plugins {
    id("syncr.java-conventions")
    application
    alias(libs.plugins.graalvm.native)
}

dependencies {
    api(project(":syncr-engine"))
    api(project(":syncr-storage-local"))
    api(project(":syncr-storage-sftp"))
    api(project(":syncr-storage-webdav"))
    api(project(":syncr-storage-ftp"))
    api(project(":syncr-storage-dropbox"))
    api(project(":syncr-storage-online"))
    api(project(":syncr-ui"))
    implementation(project(":syncr-about"))
    implementation(libs.picocli)
    runtimeOnly(libs.slf4j.nop)
    testImplementation(testFixtures(project(":syncr-storage-sftp")))
    testImplementation(testFixtures(project(":syncr-storage-webdav")))
    testImplementation(testFixtures(project(":syncr-storage-ftp")))
    testImplementation(testFixtures(project(":syncr-storage-dropbox")))
    testImplementation(project(":syncr-testkit"))
}

// Use the same service descriptors as standalone SPI consumers. Only production
// dependencies participate, so test fixtures cannot leak into either distribution.
abstract class GenerateStorageRegistry : DefaultTask() {
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun generate() {
        val service = "META-INF/services/io.fginc.syncr.storage.spi.StorageProviderFactory"
        val factories = sortedSetOf<String>()
        fun read(lines: List<String>) {
            for (line in lines) {
                val name = line.substringBefore('#').trim()
                if (name.isEmpty()) continue
                require(SourceVersion.isName(name)) { "Invalid factory name in $service: $name" }
                factories.add(name)
            }
        }
        for (entry in classpath) {
            if (entry.isDirectory) {
                entry.resolve(service).takeIf { it.isFile }?.let { read(it.readLines()) }
            } else if (entry.extension == "jar") {
                ZipFile(entry).use { jar ->
                    val descriptor = jar.getEntry(service) ?: return@use
                    jar.getInputStream(descriptor).bufferedReader().use { read(it.readLines()) }
                }
            }
        }
        check(factories.isNotEmpty()) { "No storage factories on the CLI runtime classpath" }
        val file = output.file("io/fginc/syncr/cli/StorageRegistry.java").get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            package io.fginc.syncr.cli;

            import io.fginc.syncr.storage.spi.Providers;

            final class StorageRegistry {
                static final Providers INSTANCE = Providers.of(java.util.List.of(
                        ${factories.joinToString(",\n                        ") { "new $it()" }}));
                private StorageRegistry() {}
            }
            """.trimIndent() + "\n"
        )
    }
}

val generateStorageRegistry = tasks.register<GenerateStorageRegistry>("generateStorageRegistry") {
    classpath.from(configurations.runtimeClasspath)
    output.set(layout.buildDirectory.dir("generated/sources/storageRegistry/java/main"))
}
sourceSets.main { java.srcDir(generateStorageRegistry.flatMap { it.output }) }

application {
    mainClass = "io.fginc.syncr.cli.SyncrCli"
    applicationName = "syncr"
}


// Portable releases carry one host-native, precisely pinned Temurin runtime. A release
// matrix must run this task on each target OS/architecture; no host binaries are mixed.
val releasePlatform = when (providers.systemProperty("os.name").get().lowercase()) {
    "linux" -> "linux"
    "mac os x", "darwin" -> "macos"
    else -> if (providers.systemProperty("os.name").get().lowercase().startsWith("windows")) "windows"
        else error("Unsupported release OS: ${System.getProperty("os.name")}")
}
val releaseArchitecture = when (providers.systemProperty("os.arch").get().lowercase()) {
    "amd64", "x86_64" -> "x86_64"
    "aarch64", "arm64" -> "aarch64"
    else -> error("Unsupported release architecture: ${System.getProperty("os.arch")}")
}
val distributionVersion = project.version.toString()
val distributionGroup = project.group.toString()
val releaseName = "syncr-$distributionVersion-$releasePlatform-$releaseArchitecture"
val runtimeModules = listOf(
    // jdeps --multi-release 25 --ignore-missing-deps --print-module-deps lib/*.jar,
    // plus runtime-loaded crypto and Unsafe providers. Keep the library API modules:
    // H2 and SSHD reference some even when syncr does not use their optional features.
    "java.base", "java.compiler", "java.desktop", "java.instrument", "java.sql", "java.naming",
    "java.logging", "java.management", "java.xml", "java.rmi", "java.net.http", "java.scripting",
    "java.security.jgss", "jdk.crypto.ec", "jdk.httpserver", "jdk.net", "jdk.unsupported",
)
val releaseJdk = providers.gradleProperty("releaseJdk").map(::File).orElse(
    javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
        .map { it.metadata.installationPath.asFile },
)
val bundleReleaseRuntime = tasks.register<BundleReleaseRuntime>("bundleReleaseRuntime") {
    description = "Builds a host-native jlink runtime from the pinned release JDK."
    group = "distribution"
    jdk = layout.dir(releaseJdk)
    expectedVersion = providers.gradleProperty("releaseJdkVersion").orElse("25.0.5.1+2")
    modules = runtimeModules
    platform = releasePlatform
    architecture = releaseArchitecture
    runtime = layout.buildDirectory.dir("release/runtime")
}
val runtimeArtifacts = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts
val cliJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
val thirdPartyTable = rootProject.layout.projectDirectory.dir("gradle/third-party")
val generateThirdPartyNotices = tasks.register<GenerateThirdPartyNotices>("generateThirdPartyNotices") {
    description = "Writes the licenses of the libraries in the portable package."
    group = "distribution"
    libraries = thirdPartyLibraries(runtimeArtifacts)
    jars.from(configurations.runtimeClasspath)
    table = thirdPartyTable
    apacheLicense = rootProject.layout.projectDirectory.file("LICENSE")
    notices = layout.buildDirectory.file("generated/notices/THIRD-PARTY-NOTICES.txt")
}
// A new library without a license entry fails here, before any package is built.
tasks.named("check") { dependsOn(generateThirdPartyNotices) }
val generateReleaseMetadata = tasks.register<GenerateReleaseMetadata>("generateReleaseMetadata") {
    description = "Inventories the actual shipping jars and runtime in a CycloneDX SBOM."
    group = "distribution"
    dependsOn(tasks.named("jar"))
    releaseVersion = distributionVersion
    platform = releasePlatform
    architecture = releaseArchitecture
    val coordinateGroup = distributionGroup
    val coordinateVersion = distributionVersion
    coordinates = runtimeArtifacts.map { artifacts ->
        artifacts.map { artifact ->
            val component = artifact.id.componentIdentifier
            val coordinate = when (component) {
                is ModuleComponentIdentifier -> "${component.group}:${component.module}:${component.version}"
                is ProjectComponentIdentifier -> "$coordinateGroup:${component.projectName}:$coordinateVersion"
                else -> error("Cannot inventory release dependency $component")
            }
            "$coordinate:${artifact.file.name}"
        }
    }
    coordinates.add(cliJar.map { "$coordinateGroup:syncr-cli:$coordinateVersion:${it.asFile.name}" })
    jars.from(configurations.runtimeClasspath, cliJar)
    runtimeRelease = bundleReleaseRuntime.flatMap { it.runtime.file("release") }
    thirdParty = thirdPartyTable.file("components.txt")
    content = layout.buildDirectory.dir("generated/release")
    sbom = layout.buildDirectory.file("releases/$releaseName.sbom.cdx.json")
}
val stageRelease = tasks.register<Sync>("stageRelease") {
    description = "Stages the CLI, bundled runtime, installers, service helpers, and notices."
    group = "distribution"
    into(layout.buildDirectory.dir("release/stage/syncr-$distributionVersion"))
    dirPermissions { unix("rwxr-xr-x") }
    filePermissions { unix("rw-r--r--") }
    from(tasks.named("installDist")) { include("lib/**") }
    from(bundleReleaseRuntime) { into("runtime") }
    from(generateReleaseMetadata.flatMap { it.content })
    from(generateThirdPartyNotices)
    from(rootProject.layout.projectDirectory.dir("packaging"))
    from(rootProject.layout.projectDirectory.files("LICENSE", "NOTICE", "README.md", "ROADMAP.md"))
    from(rootProject.layout.projectDirectory.dir("docs")) { into("docs") }
    from(rootProject.layout.projectDirectory.dir("tools")) {
        include("upgrade.py", "verify_distribution.py")
        into("tools")
    }
    // Preserve executable launchers in the staged tree as well as in the archive.
    eachFile {
        if (path == "bin/syncr" || path.endsWith(".sh") || path.startsWith("runtime/bin/") ||
            path == "runtime/lib/jspawnhelper" || path == "runtime/lib/jexec") {
            permissions { unix("rwxr-xr-x") }
        }
    }
}
val releaseArchive = tasks.register<Zip>("releaseArchive") {
    description = "Builds the portable release ZIP for this host OS and architecture."
    group = "distribution"
    archiveFileName = "$releaseName.zip"
    destinationDirectory = layout.buildDirectory.dir("releases")
    from(stageRelease) { into("syncr-$distributionVersion") }
    eachFile {
        val relative = path.substringAfter('/')
        if (relative == "bin/syncr" || relative.endsWith(".sh") || relative.startsWith("runtime/bin/") ||
            relative == "runtime/lib/jspawnhelper" || relative == "runtime/lib/jexec") {
            permissions { unix("rwxr-xr-x") }
        }
    }
}
val releaseChecksums = tasks.register<GenerateReleaseChecksums>("releaseChecksums") {
    description = "Writes the SHA-256 manifest to sign and publish with the release ZIP and SBOM."
    group = "distribution"
    artifacts.from(releaseArchive.flatMap { it.archiveFile }, generateReleaseMetadata.flatMap { it.sbom })
    manifest = layout.buildDirectory.file("releases/$releaseName.zip.sha256")
}

abstract class GeneratePicocliReflectConfig : DefaultTask() {
    @get:InputDirectory
    abstract val classesDir: DirectoryProperty

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun generate() {
        val root = classesDir.get().asFile
        val names = root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".class") }
            .map { it.toRelativeString(root).removeSuffix(".class").replace(File.separatorChar, '.') }
            .filter { it.startsWith("io.fginc.syncr.cli.") }
            .sorted()
            .plus("picocli.CommandLine\$HelpCommand")
        val json =
            names.joinToString(",\n", "[\n", "\n]\n") { name ->
                "  {\"name\":\"$name\",\"allDeclaredConstructors\":true,\"allDeclaredMethods\":true,\"allDeclaredFields\":true}"
            }
        val file = output.get().asFile
        file.parentFile.mkdirs()
        file.writeText(json)
    }
}

val picocliReflectDir = layout.buildDirectory.dir("generated/picocli-reflect")

val generatePicocliReflectConfig = tasks.register<GeneratePicocliReflectConfig>("generatePicocliReflectConfig") {
    description = "Writes GraalVM reflection metadata for picocli command classes."
    classesDir = layout.buildDirectory.dir("classes/java/main")
    output = picocliReflectDir.map { it.file("reflect-config.json") }
    dependsOn("classes")
}

graalvmNative {
    testSupport.set(false)
    // Allow Gradle and jlink to run on Temurin while native-image uses GRAALVM_HOME.
    toolchainDetection.set(!providers.environmentVariable("GRAALVM_HOME").isPresent)
    binaries {
        named("main") {
            imageName.set("syncrn")
            mainClass.set("io.fginc.syncr.cli.SyncrCli")
            sharedLibrary.set(false)
            resources.autodetect()
            configurationFileDirectories.from(picocliReflectDir)
            // These three end up in the image heap: SSHD registers two NIO FileSystemProviders,
            // and slf4j's loggers come with them. The rest of org.apache.sshd must NOT be here --
            // JceRandom caches a global SecureRandom in a static field, and initializing that at
            // build time would bake one machine's seed into every copy of the binary.
            buildArgs.add("--initialize-at-build-time=org.apache.sshd.sftp.client.fs.SftpFileSystemProviderFacade,org.apache.sshd.common.file.root.RootedFileSystemProvider,org.slf4j,org.bouncycastle")
            // The Dropbox SDK opens HttpsURLConnection. An image leaves the https URL handler out
            // unless asked, and every Dropbox request then fails before a socket is opened.
            buildArgs.add("--enable-url-protocols=https")
        }
    }
}

// Beside the image, where the app build scripts expect them.
val nativeNotices = layout.buildDirectory.file("native/THIRD-PARTY-NOTICES.txt")
val generateNativeNotices = tasks.register<GenerateThirdPartyNotices>("generateNativeNotices") {
    description = "Writes the licenses of the libraries and of the Java runtime inside the native image."
    group = "distribution"
    libraries = thirdPartyLibraries(runtimeArtifacts)
    jars.from(configurations.runtimeClasspath)
    table = thirdPartyTable
    apacheLicense = rootProject.layout.projectDirectory.file("LICENSE")
    // The same choice as native-image itself: GRAALVM_HOME, then the detected toolchain.
    val configured = providers.environmentVariable("GRAALVM_HOME")
    val home = if (configured.isPresent) configured.map(::File) else providers.provider {
        graalvmNative.binaries.getByName("main").javaLauncher.get().metadata.installationPath.asFile
    }
    nativeImageJdk = layout.dir(home)
    nativeImageRelease = home.map { it.resolve("release").readText() }
    notices = nativeNotices
}

tasks.named("nativeCompile") {
    dependsOn(generatePicocliReflectConfig)
    finalizedBy(generateNativeNotices)
}

/**
 * Installs the distribution for the current user with its own Java runtime,
 * and puts a `syncr` launcher on the PATH:
 *
 *   ./gradlew installSyncrJvm                    # ~/.local/share/syncr (+ runtime/), ~/.local/bin/syncr
 *   ./gradlew installSyncrJvm -Psyncr.bin=/usr/local/bin -Psyncr.home=/opt/syncr
 *   ./gradlew installSyncrJvm -Psyncr.java=/path/to/jdk-25   # use that JDK instead of a jlinked runtime
 *
 * The runtime is produced with jlink from the same Java 25 toolchain the
 * build compiles with, so the installed command does not depend on which
 * `java` is on the PATH. On Windows a `syncr.cmd` shim is written.
 */
abstract class InstallLocal : DefaultTask() {
    @get:InputDirectory
    abstract val dist: DirectoryProperty

    @get:Input
    abstract val home: Property<String>

    @get:Input
    abstract val bin: Property<String>

    /** JAVA_HOME to use instead of jlinking; empty means jlink. */
    @get:Input
    abstract val javaHome: Property<String>

    /** The toolchain JDK whose jlink builds the runtime. */
    @get:Input
    abstract val toolchainJdk: Property<String>

    @get:Input
    abstract val modules: ListProperty<String>

    @get:Inject
    abstract val fs: FileSystemOperations

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun install() {
        val appDir = File(home.get())
        val binDir = File(bin.get())
        fs.delete { delete(appDir) }
        fs.copy {
            from(dist)
            into(appDir)
        }
        val runtime: File
        if (javaHome.get().isNotBlank()) {
            runtime = File(javaHome.get())
            require(runtime.resolve("bin/java").exists() || runtime.resolve("bin/java.exe").exists()) {
                "syncr.java=${runtime} has no bin/java"
            }
        } else {
            runtime = appDir.resolve("runtime")
            val jdk = File(toolchainJdk.get())
            val jlink = jdk.resolve("bin/jlink").takeIf { it.exists() } ?: jdk.resolve("bin/jlink.exe")
            exec.exec {
                commandLine(
                    jlink.absolutePath,
                    "--add-modules", modules.get().joinToString(","),
                    *jlinkStripDebugArgs().toTypedArray(),
                    "--no-man-pages", "--no-header-files", "--compress", "zip-6",
                    "--output", runtime.absolutePath,
                )
            }
        }
        binDir.mkdirs()
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val launcher: File
        if (windows) {
            launcher = binDir.resolve("syncr.cmd")
            launcher.writeText(
                "@echo off\r\nset \"JAVA_HOME=${runtime.absolutePath}\"\r\ncall \"${appDir.resolve("bin/syncr.bat")}\" %*\r\n",
            )
        } else {
            launcher = binDir.resolve("syncr")
            val target = appDir.resolve("bin/syncr")
            target.setExecutable(true)
            Files.deleteIfExists(launcher.toPath())
            launcher.writeText(
                "#!/bin/sh\nexport JAVA_HOME=\"${runtime.absolutePath}\"\nexec \"${target.absolutePath}\" \"\$@\"\n",
            )
            launcher.setExecutable(true)
        }
        val onPath = (System.getenv("PATH") ?: "")
            .split(File.pathSeparator)
            .any { File(it).absoluteFile == binDir.absoluteFile }
        logger.lifecycle("installed syncr to {} with runtime {}; launcher at {}", appDir, runtime, launcher)
        if (!onPath) {
            logger.lifecycle("{} is not on your PATH; add it, for example: export PATH=\"{}:\$PATH\"", binDir, binDir)
        }
    }
}

abstract class InstallNative : DefaultTask() {
    @get:InputFile
    abstract val image: RegularFileProperty

    @get:Input
    abstract val bin: Property<String>

    @get:Input
    abstract val imageName: Property<String>

    @get:OutputFile
    abstract val installed: RegularFileProperty

    @TaskAction
    fun install() {
        val destDir = File(bin.get())
        destDir.mkdirs()
        val dest = destDir.resolve(imageName.get())
        image.get().asFile.copyTo(dest, overwrite = true)
        dest.setExecutable(true)
        logger.lifecycle("installed native syncrn at {}", dest)
    }
}

tasks.register<InstallNative>("installSyncrNative") {
    description = "Installs the GraalVM native syncrn binary onto the PATH (requires native-image)."
    group = "distribution"
    dependsOn("nativeCompile")
    val userHome = providers.systemProperty("user.home")
    val binDir = providers.gradleProperty("syncr.bin").orElse(userHome.map { "$it/.local/bin" })
    val name = if (providers.systemProperty("os.name").get().lowercase().contains("win")) "syncrn.exe" else "syncrn"
    imageName = name
    bin = binDir
    image = layout.buildDirectory.file("native/nativeCompile/$name")
    installed.fileProvider(binDir.map { File(it, name) })
}

abstract class UninstallNative : DefaultTask() {
    @get:Input
    abstract val bin: Property<String>

    @get:Input
    abstract val imageName: Property<String>

    @TaskAction
    fun uninstall() {
        val installed = File(bin.get()).resolve(imageName.get())
        if (installed.exists()) {
            check(installed.delete()) { "could not remove $installed" }
            logger.lifecycle("removed native {}", installed)
        } else {
            logger.lifecycle("no native binary at {}", installed)
        }
    }
}

tasks.register<UninstallNative>("uninstallSyncrNative") {
    description = "Removes the native syncrn binary from the PATH."
    group = "distribution"
    val userHome = providers.systemProperty("user.home")
    bin = providers.gradleProperty("syncr.bin").orElse(userHome.map { "$it/.local/bin" })
    imageName = if (providers.systemProperty("os.name").get().lowercase().contains("win")) "syncrn.exe" else "syncrn"
}

val nativeReleaseName = "$releaseName-native"
val nativeImageName = if (providers.systemProperty("os.name").get().lowercase().contains("win")) "syncrn.exe" else "syncrn"
val macosNativeRelease = releasePlatform == "macos"
val stageNativeRelease = tasks.register<StageNativeRelease>("stageNativeRelease") {
    description = "Stages the native image as syncr plus any GraalVM JDK sidecar libraries."
    group = "distribution"
    dependsOn("nativeCompile")
    enabled = macosNativeRelease
    imageDirectory = layout.buildDirectory.dir("native/nativeCompile")
    imageFileName = nativeImageName
    documents.from(rootProject.layout.projectDirectory.files("LICENSE", "NOTICE"), generateNativeNotices)
    destination = layout.buildDirectory.dir("release/native-stage")
}
val nativeReleaseArchive = tasks.register<Tar>("nativeReleaseArchive") {
    description = "Builds the macOS native CLI tarball consumed by the Homebrew formula."
    group = "distribution"
    enabled = macosNativeRelease
    dependsOn(stageNativeRelease)
    archiveFileName = "$nativeReleaseName.tar.gz"
    destinationDirectory = layout.buildDirectory.dir("releases")
    compression = Compression.GZIP
    from(layout.buildDirectory.dir("release/native-stage"))
    eachFile { permissions { unix(if (path in listOf("LICENSE", "NOTICE", "THIRD-PARTY-NOTICES.txt")) "rw-r--r--" else "rwxr-xr-x") } }
}
val nativeReleaseChecksums = tasks.register<GenerateReleaseChecksums>("nativeReleaseChecksums") {
    description = "Writes the SHA-256 manifest for the native macOS CLI tarball."
    group = "distribution"
    enabled = macosNativeRelease
    artifacts.from(nativeReleaseArchive.flatMap { it.archiveFile })
    manifest = layout.buildDirectory.file("releases/$nativeReleaseName.tar.gz.sha256")
}

rootProject.tasks.named<Sync>("assembleRelease") {
    from(releaseChecksums)
    from(releaseChecksums.map { it.artifacts })
}

if (macosNativeRelease && releaseArchitecture == "aarch64") {
    val appName = "$releaseName-app.zip"
    val appBuild = rootProject.layout.projectDirectory.dir("macos/SyncrMenuBar/build")
    val appArchive = tasks.register<Exec>("appReleaseArchive") {
        group = "distribution"
        description = "Bundle the native CLI in the macOS menu bar app for local testing."
        dependsOn("nativeCompile", generateNativeNotices)
        workingDir(rootProject.layout.projectDirectory)
        val signing = when (providers.gradleProperty("syncr.macSigning").orElse("adhoc").get()) {
            "adhoc" -> "--ad-hoc"
            "developer-id" -> "--require-developer-id"
            "notarize" -> "--notarize"
            else -> error("syncr.macSigning must be adhoc, developer-id or notarize")
        }
        commandLine("macos/SyncrMenuBar/build-app.sh", "release", "--archive", "--prebuilt-cli", signing)
        environment("SYNCR_APP_VERSION", distributionVersion)
        outputs.files(appBuild.file(appName), appBuild.file("$appName.sha256"))
        // SwiftPM tracks the Swift sources. Always refresh the embedded image and signature.
        outputs.upToDateWhen { false }
    }
    rootProject.tasks.named<Sync>("assembleRelease") {
        from(nativeReleaseChecksums)
        from(nativeReleaseChecksums.map { it.artifacts })
        from(appArchive)
    }
}

// Not part of assembleRelease on Windows: packaging the JVM distribution there needs no GraalVM.
if (releasePlatform == "windows" && releaseArchitecture == "x86_64") {
    val appSource = rootProject.layout.projectDirectory.dir("windows/SyncrTray")
    val appName = "$releaseName-app.zip"
    tasks.register<Exec>("appReleaseArchive") {
        group = "distribution"
        description = "Builds the Windows app: a native icon with the native CLI beside it."
        dependsOn("nativeCompile", generateNativeNotices)
        workingDir(rootProject.layout.projectDirectory)
        commandLine(
            "powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-File", appSource.file("build-app.ps1").asFile.path,
            "-Cli", layout.buildDirectory.file("native/nativeCompile/syncrn.exe").get().asFile.path,
            "-Notices", nativeNotices.get().asFile.path,
            "-Version", distributionVersion,
        )
        inputs.files(fileTree(appSource) { exclude("build/**") }).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.file(layout.buildDirectory.file("native/nativeCompile/syncrn.exe"))
        inputs.file(nativeNotices)
        outputs.files(appSource.file("build/$appName"), appSource.file("build/$appName.sha256"))
        // Signing depends on the current certificate store and timestamp service.
        outputs.upToDateWhen { false }
    }
}

tasks.register<InstallLocal>("installSyncrJvm") {
    description = "Installs the syncr CLI with its own Java runtime for the current user and links it onto the PATH."
    group = "distribution"
    dependsOn("installDist")
    val userHome = providers.systemProperty("user.home")
    dist = layout.buildDirectory.dir("install/syncr")
    home = providers.gradleProperty("syncr.home").orElse(userHome.map { "$it/.local/share/syncr" })
    bin = providers.gradleProperty("syncr.bin").orElse(userHome.map { "$it/.local/bin" })
    javaHome = providers.gradleProperty("syncr.java").orElse("")
    toolchainJdk = javaToolchains
        .launcherFor { languageVersion = JavaLanguageVersion.of(25) }
        .map { it.metadata.installationPath.asFile.absolutePath }
    // H2 needs sql/naming/management, SSHD rmi/jgss, WebDAV net.http, and the UI httpserver.
    modules = runtimeModules
}

/**
 * Undoes `installSyncrJvm`; pass the same -Psyncr.home / -Psyncr.bin the install was given.
 * Synchronised folders and `~/.config/syncr` are left alone.
 */
tasks.register<UninstallUserInstall>("uninstallSyncrJvm") {
    description = "Removes the user-level syncr CLI install and its launcher from the PATH."
    group = "distribution"
    val userHome = providers.systemProperty("user.home")
    home = providers.gradleProperty("syncr.home").orElse(userHome.map { "$it/.local/share/syncr" })
    bin = providers.gradleProperty("syncr.bin").orElse(userHome.map { "$it/.local/bin" })
    launcherName = "syncr"
}

tasks.test {
    // Help-text assertions must not depend on the runner's terminal/color environment.
    systemProperty("picocli.ansi", "false")
    // init/connect register roots for the daemon: keep the tests' registry out of the developer's ~/.config.
    systemProperty("syncr.config", layout.buildDirectory.dir("test-config").get().asFile.absolutePath)
    useJUnitPlatform { excludeTags("provider-live") }
    // Nextcloud and Apache mod_dav stay off the default build (SYN-021).
    if (providers.environmentVariable("SYNCR_LIVE_WEBDAV").orElse("0").get() != "1") {
        useJUnitPlatform { excludeTags("live") }
    }
}

tasks.register<Test>("providerLiveSmoke") {
    description = "Runs two-client smoke against a disposable provider configured by SYNCR_LIVE_PROVIDER_CONFIG."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("provider-live") }
    outputs.upToDateWhen { false }
}
