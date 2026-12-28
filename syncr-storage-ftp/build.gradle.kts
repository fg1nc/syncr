plugins {
    id("syncr.library")
    `java-test-fixtures`
}

description = "syncr storage over FTP and FTPS."

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.commons.net)
    testFixturesApi(libs.ftpserver.core)
    testImplementation(project(":syncr-testkit"))
    testRuntimeOnly(libs.slf4j.nop)
}
