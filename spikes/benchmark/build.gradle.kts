// SYN-029 measurement harness. Nothing here ships: it drives the real engine, counts what the
// real providers are asked to do, and writes the numbers the cost model has so far only predicted.
//
// The scenarios are tagged `benchmark` and excluded unless SYNCR_BENCHMARK=1, because a build
// that runs them is a build nobody waits for:
//
//   SYNCR_BENCHMARK=1 ./gradlew :spikes:benchmark:test --tests '*Benchmarks*'
//
// Results are written to spikes/benchmark/build/benchmark.json and published, with the hardware
// they were measured on, under docs/evidence.

plugins {
    id("syncr.java-conventions")
}

dependencies {
    testImplementation(project(":syncr-engine"))
    testImplementation(project(":syncr-storage-local"))
    testImplementation(project(":syncr-testkit"))
    testImplementation(project(":syncr-storage-webdav"))
    testImplementation(project(":syncr-storage-sftp"))
    testImplementation(project(":syncr-storage-ftp"))
    testImplementation(testFixtures(project(":syncr-storage-ftp")))
}

tasks.test {
    // The streaming ceiling forks a JVM with a chosen -Xmx; it needs this module's classpath.
    val benchmarkClasspath = sourceSets.test.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dbenchmark.classpath=" + benchmarkClasspath.asPath)
    })
    useJUnitPlatform {
        if (System.getenv("SYNCR_BENCHMARK") != "1") {
            excludeTags("benchmark")
        }
    }
    // A corpus of real files through real encryption: the default heap hides nothing, but a
    // measurement that swaps is a measurement of the machine's memory pressure instead.
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed")
        showStandardStreams = true
    }
}
