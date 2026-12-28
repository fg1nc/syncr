plugins {
    id("syncr.java-conventions")
    `java-test-fixtures`
}

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.commons.net)
    testFixturesApi(libs.ftpserver.core)
    testImplementation(project(":syncr-testkit"))
    testRuntimeOnly(libs.slf4j.nop)
}
