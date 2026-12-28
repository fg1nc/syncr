plugins {
    id("syncr.java-conventions")
}

dependencies {
    api(project(":syncr-storage-spi"))
    testImplementation(project(":syncr-testkit"))
}
