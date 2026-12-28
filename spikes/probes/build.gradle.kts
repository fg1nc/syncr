// SYN-004 probes. Throwaway: proves that the candidate dependencies run on the
// Java 25 baseline and compares database durability and migrations. Nothing here is
// shipped; the module can be deleted once ADR-002/ADR-003 are closed.

plugins {
    id("syncr.java-conventions")
}

dependencies {
    testImplementation(libs.h2)
    testImplementation(libs.hsqldb)
    testImplementation(libs.bouncycastle.prov)
    testImplementation(libs.commons.net)
    testImplementation(libs.dropbox.core.sdk)
}

sourceSets.test {
    resources.srcDir(rootProject.file("syncr-state-h2/src/main/resources"))
}

tasks.test {
    // The durability probe forks a child JVM that needs the same classpath.
    val probeClasspath = sourceSets.test.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dprobe.classpath=" + probeClasspath.asPath) })
    testLogging {
        events("passed", "failed")
        showStandardStreams = true
    }
}
