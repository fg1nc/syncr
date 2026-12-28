plugins {
    id("syncr.java-conventions")
    `java-test-fixtures`
}

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.sshd.sftp)
    testFixturesApi(libs.sshd.sftp)
    testFixturesApi(libs.sshd.core)
    testImplementation(project(":syncr-testkit"))
    testRuntimeOnly(libs.slf4j.nop)
}
