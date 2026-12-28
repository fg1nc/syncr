plugins {
    id("syncr.library")
}

description = "The synchronization engine of syncr: create, connect, sync, verify and restore an encrypted folder."

dependencies {
    api(project(":syncr-model"))
    api(project(":syncr-format"))
    api(project(":syncr-crypto"))
    api(project(":syncr-storage-spi"))
    api(project(":syncr-state-h2"))
    api(project(":syncr-filesystem"))
    implementation(libs.bouncycastle.prov)
    testImplementation(project(":syncr-storage-local"))
    testImplementation(project(":syncr-testkit"))
}

tasks.test {
    val peerTestClasspath = sourceSets.test.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dprobe.classpath=" + peerTestClasspath.asPath) })
    // Convergence traces (SYN-016) are written here for every seed, so a failure can be replayed.
    systemProperty("simulator.traceDir", layout.buildDirectory.dir("simulator").get().asFile.absolutePath)
}
