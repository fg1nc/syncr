plugins {
    id("syncr.library")
}

description = "syncr storage in a directory, including mounted network shares."

dependencies {
    api(project(":syncr-storage-spi"))
    testImplementation(project(":syncr-testkit"))
}
