plugins {
    id("syncr.java-conventions")
    `java-test-fixtures`
}

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.dropbox.core.sdk)
    testImplementation(project(":syncr-testkit"))
}
