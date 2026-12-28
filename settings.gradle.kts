plugins {
    // Lets a clean checkout provision the pinned JDK when none is installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "syncr"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

// Module boundaries from ROADMAP.md section 4. Dependency edges between them
// are declared in each module's build file; the pure model has none.
include("syncr-model")
include("syncr-about")
include("syncr-crypto")
include("syncr-format")
include("syncr-storage-spi")
include("syncr-state-h2")
include("syncr-filesystem")
include("syncr-engine")
include("syncr-storage-local")
include("syncr-storage-sftp")
include("syncr-storage-webdav")
include("syncr-storage-ftp")
include("syncr-storage-dropbox")
include("syncr-ui")
include("syncr-cli")
include("syncr-testkit")

// The relay service has its own license and release. The application builds and passes its tests without it.
if (file("syncr-relay").isDirectory) include("syncr-relay")

// Throwaway probes for SYN-004; they never ship and may be deleted after M0.
include("spikes:probes")

// SYN-029 measurement harness. It never ships either, and its scenarios are opt-in:
// a benchmark in every build would be a slow test nobody reads.
include("spikes:benchmark")
include("syncr-storage-online")
