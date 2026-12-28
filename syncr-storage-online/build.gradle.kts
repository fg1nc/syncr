plugins {
    id("syncr.java-conventions")
}

dependencies {
    api(project(":syncr-storage-spi"))
    implementation(libs.jackson.core)
    testImplementation(project(":syncr-testkit"))
}
