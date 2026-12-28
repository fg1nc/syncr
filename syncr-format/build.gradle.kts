plugins {
    id("syncr.library")
}

description = "The binary format of syncr repositories."

dependencies {
    api(project(":syncr-model"))
    api(project(":syncr-crypto"))
}

tasks.test {
    // `./gradlew :syncr-format:test -Dfixtures.write=<dir>` regenerates the format fixtures.
    providers.systemProperty("fixtures.write").orNull?.let { systemProperty("fixtures.write", it) }
}
