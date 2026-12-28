plugins {
    id("syncr.library")
}

description = "The local state of a syncr folder, in an embedded H2 database."

dependencies {
    api(project(":syncr-model"))
    implementation(project(":syncr-crypto"))
    implementation(libs.h2)
}

tasks.test {
    // Crash and second-writer tests fork a child JVM that needs the same classpath.
    val probeClasspath = sourceSets.test.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dprobe.classpath=" + probeClasspath.asPath) })
}
