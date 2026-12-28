plugins {
    id("syncr.library")
    `java-test-fixtures`
}

description = "syncr storage over WebDAV."

dependencies {
    api(project(":syncr-storage-spi"))
    testImplementation(project(":syncr-testkit"))
}

tasks.test {
    // Nextcloud and Apache mod_dav stay off the default build (SYN-021).
    if (providers.environmentVariable("SYNCR_LIVE_WEBDAV").orElse("0").get() != "1") {
        useJUnitPlatform { excludeTags("live") }
    }
}
