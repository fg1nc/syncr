// Conventions every syncr module shares (SYN-005): pinned toolchain, JUnit 6,
// strict compilation, locked dependencies, reproducible archives and one
// formatter. Module build files declare only their dependencies.

import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    `java-library`
    id("com.diffplug.spotless")
    id("com.adarshr.test-logger")
}

val libs = the<VersionCatalogsExtension>().named("libs")

group = "io.fginc.syncr"
version = rootProject.version

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.findVersion("java").get().requiredVersion.toInt())
    }
    withSourcesJar()
}

dependencyLocking {
    lockAllConfigurations()
}

dependencies {
    testImplementation(platform(libs.findLibrary("junit-bom").get()))
    testImplementation(libs.findLibrary("junit-jupiter").get())
    testRuntimeOnly(libs.findLibrary("junit-platform-launcher").get())
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = libs.findVersion("java").get().requiredVersion.toInt()
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial,-this-escape", "-Werror"))
}

tasks.withType<Javadoc>().configureEach {
    options.encoding = "UTF-8"
}

// Byte-identical archives from the same commit, whatever the machine or clock.
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    dirPermissions { unix("rwxr-xr-x") }
    filePermissions { unix("rw-r--r--") }
}

// The commit shown by --version (syncr-about) must not run every test again.
normalization {
    runtimeClasspath {
        properties("io/fginc/syncr/about/build.properties") {
            ignoreProperty("time")
            ignoreProperty("commit")
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
    // Gradle's cache key for a test task covers its classpath and sources, not the machine
    // running it, and the CI jobs share one cache. Without this the first platform to finish
    // answers for all three: a matrix job reports success for tests it never executed, which
    // is exactly backwards for a project whose open defects are all platform-specific.
    inputs.property("os.name", System.getProperty("os.name"))
    inputs.property("os.arch", System.getProperty("os.arch"))
}

configure<SpotlessExtension> {
    java {
        target("src/**/*.java")
        palantirJavaFormat(libs.findVersion("palantir-java-format").get().requiredVersion)
        removeUnusedImports()
        trimTrailingWhitespace()
        endWithNewline()
    }
}

// `./gradlew resolveAndLockAll --write-locks` rewrites every module's gradle.lockfile.
tasks.register("resolveAndLockAll") {
    description = "Resolves every resolvable configuration so --write-locks can record it."
    group = "help"
    notCompatibleWithConfigurationCache("resolves all configurations eagerly")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) { "run with --write-locks" }
    }
    doLast {
        configurations.filter { it.isCanBeResolved }.forEach { it.resolve() }
    }
}
