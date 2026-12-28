// Root build. Shared conventions live in buildSrc/src/main/kotlin/syncr.java-conventions.gradle.kts;
// versions in gradle/libs.versions.toml; per-module lockfiles in <module>/gradle.lockfile.

group = "io.fginc.syncr"
version = providers.gradleProperty("releaseVersion")
    .orElse(providers.fileContents(rootProject.layout.projectDirectory.file("VERSION")).asText.map { it.trim() })
    .get()
    .also {
        require(it.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+"))) {
            "VERSION / -PreleaseVersion must be X.Y.Z such as 0.1.0 (without a leading v or suffix)"
        }
    }

// `./gradlew installSyncrJvm` from the root: the CLI's user-level install (see syncr-cli/build.gradle.kts).
tasks.register("installSyncrJvm") {
    description = "Installs the syncr CLI for the current user and links it into a directory on the PATH."
    group = "distribution"
    dependsOn(":syncr-cli:installSyncrJvm")
}

tasks.register("uninstallSyncrJvm") {
    description = "Removes the user-level syncr CLI install and its launcher from the PATH."
    group = "distribution"
    dependsOn(":syncr-cli:uninstallSyncrJvm")
}

tasks.register("installSyncrNative") {
    description = "Installs the GraalVM native syncrn binary onto the PATH (requires native-image)."
    group = "distribution"
    dependsOn(":syncr-cli:installSyncrNative")
}

tasks.register("uninstallSyncrNative") {
    description = "Removes the native syncrn binary from the PATH."
    group = "distribution"
    dependsOn(":syncr-cli:uninstallSyncrNative")
}

// Same developer entry points as Legio. Persistent installs above stay independent of this checkout.
val devBin = providers.gradleProperty("binDir").orElse("~/.local/bin").map {
    if (it == "~" || it.startsWith("~/")) System.getProperty("user.home") + it.drop(1) else it
}
val devNative = providers.gradleProperty("native").map { it != "false" }.getOrElse(false)
for (uninstall in listOf(false, true)) {
    tasks.register<DevLaunchers>(if (uninstall) "devUninstall" else "devInstall") {
        group = "application"
        description = if (uninstall) "Remove the development launcher from ~/.local/bin or -PbinDir."
            else "Link syncr into ~/.local/bin or -PbinDir. Use -Pnative for the native CLI."
        binDir.set(file(devBin.get()))
        checkout.set(layout.projectDirectory)
        nativeCli.set(devNative)
        remove.set(uninstall)
        if (!uninstall) {
            dependsOn(if (devNative) ":syncr-cli:nativeCompile" else ":syncr-cli:installDist")
        }
    }
}

// Modules contribute the exact outputs of their checksum tasks, excluding stale versions.
tasks.register<Sync>("assembleRelease") {
    group = "distribution"
    description = "Collect release packages and checksums for this host in build/releases."
    into(layout.buildDirectory.dir("releases"))
}

// The modules that apply syncr.library, laid out as a Maven repository in build/maven.
val stageLibraries = tasks.register("stageLibraries") {
    group = "distribution"
    description = "Collect the libraries for Maven Central in build/maven."
}
subprojects {
    plugins.withId("maven-publish") {
        stageLibraries.configure { dependsOn(tasks.named("publishAllPublicationsToStagingRepository")) }
    }
}
