// A project of its own that uses syncr as a library. From the root of the checkout:
//
//   ./gradlew -p examples/library run                      # the version below, from its release
//   ./gradlew stageLibraries
//   ./gradlew -p examples/library run -Pstaged             # the libraries of this checkout

plugins {
    application
}

val staged = providers.gradleProperty("staged").isPresent
val syncrVersion = if (staged) file("../../VERSION").readText().trim() else "0.4.1"

repositories {
    exclusiveContent {
        forRepository {
            // The files of a GitHub release. Each JAR comes with metadata that names its dependencies.
            ivy {
                url = if (staged) uri("../../build/libraries") else uri("https://github.com/fg1nc/syncr/releases/download")
                patternLayout { artifact((if (staged) "" else "v[revision]/") + "[artifact]-[revision].[ext]") }
                metadataSources { gradleMetadata() }
            }
        }
        filter { includeGroup("io.fginc.syncr") }
    }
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
