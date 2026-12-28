plugins {
    id("syncr.library")
}

description = "The data model of syncr: versions, vector clocks, paths and history. No dependencies."

// The model has no runtime dependencies on purpose: no JDBC, no filesystem,
// no provider SDK (SYN-034 acceptance). The check below keeps it that way.
abstract class NoRuntimeDependencies : DefaultTask() {
    @get:InputFiles
    abstract val classpath: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val files = classpath.files
        require(files.isEmpty()) { "syncr-model must stay dependency-free, found: $files" }
    }
}

val noRuntimeDependencies = tasks.register<NoRuntimeDependencies>("noRuntimeDependencies") {
    description = "Fails if syncr-model gains a runtime dependency."
    group = "verification"
    classpath.from(configurations.runtimeClasspath)
}

tasks.check {
    dependsOn(noRuntimeDependencies)
}
