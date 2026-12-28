plugins {
    id("syncr.library")
    `java-test-fixtures`
}

description = "syncr storage in Dropbox."

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.dropbox.core.sdk)
    testImplementation(project(":syncr-testkit"))
}
