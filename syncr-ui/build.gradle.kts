plugins {
    id("syncr.java-conventions")
}

dependencies {
    api(project(":syncr-engine"))
    implementation(project(":syncr-about"))
    testImplementation(project(":syncr-testkit"))
    testImplementation(project(":syncr-storage-local"))
    testImplementation(project(":syncr-storage-sftp"))
    testImplementation(testFixtures(project(":syncr-storage-sftp")))
}

tasks.test {
    // The published entrance is the one a proxy addresses by name, so its tests have to send a
    // Host header; java.net.http refuses that header unless it is allowed explicitly.
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "host")
}
