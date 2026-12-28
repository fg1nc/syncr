plugins {
    id("syncr.library")
}

description = "The conformance tests a syncr storage provider must pass."

dependencies {
    api(project(":syncr-model"))
    api(project(":syncr-storage-spi"))
    // The conformance suite is a JUnit test base class that provider modules extend.
    api(platform(libs.junit.bom))
    api(libs.junit.jupiter)
}

tasks.test {
    // Failing simulator traces are written here for replay and shrinking.
    systemProperty("simulator.traceDir", layout.buildDirectory.dir("simulator").get().asFile.absolutePath)
}
