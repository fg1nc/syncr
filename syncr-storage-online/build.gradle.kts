plugins {
    id("syncr.library")
}

description = "syncr storage in Amazon S3 and Google Drive. Experimental."

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.jackson.core)
    testImplementation(project(":syncr-testkit"))
}
