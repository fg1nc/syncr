// A project of its own that uses syncr as a library. From the root of the checkout:
//
//   ./gradlew -p examples/library run                      # the version below, from Maven Central
//   ./gradlew stageLibraries
//   ./gradlew -p examples/library run -Pstaged             # the libraries of this checkout

plugins {
    application
}

val staged = providers.gradleProperty("staged").isPresent
val syncrVersion = if (staged) file("../../VERSION").readText().trim() else "0.4.0"

repositories {
    if (staged) maven(url = uri("../../build/maven"))
    mavenCentral()
}

dependencies {
    implementation("io.fginc.syncr:syncr-engine:$syncrVersion")
    // One module for each storage the program supports. Providers.discover() finds them.
    runtimeOnly("io.fginc.syncr:syncr-storage-local:$syncrVersion")
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

application {
    mainClass = "example.TwoDevices"
}
