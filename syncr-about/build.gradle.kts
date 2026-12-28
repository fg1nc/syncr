plugins {
    id("syncr.library")
}

description = "The version and build information of syncr."

// What --version prints, shared by syncr and syncr-relay. No dependencies: the relay ships without
// the engine.

val commit = providers.of(CommitInfo::class) {
    parameters.checkout = rootProject.layout.projectDirectory
}

val generateBuildProperties = tasks.register<WriteProperties>("generateBuildProperties") {
    destinationFile = layout.buildDirectory.file("generated/about/build.properties")
    property("version", project.version.toString())
    property("time", commit.map { it.substringBefore(' ') }.orElse(""))
    property("commit", commit.map { it.substringAfter(' ') }.orElse(""))
}

tasks.processResources {
    from(generateBuildProperties) { into("io/fginc/syncr/about") }
}
