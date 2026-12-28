// A module that other projects may depend on. Each release carries its JAR and its Gradle metadata,
// which names its dependencies. See docs/LIBRARY.md.
//
//   ./gradlew stageLibraries    # every library, in build/libraries

plugins {
    id("syncr.java-conventions")
    // Only to generate the metadata. Nothing is sent to a Maven repository.
    `maven-publish`
}

tasks.withType<Jar>().configureEach {
    from(rootProject.layout.projectDirectory.files("LICENSE", "NOTICE")) { into("META-INF") }
}

// The metadata must name only what a release carries: no sources, no test servers of a storage module.
val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["sourcesElements"]) { skip() }
pluginManager.withPlugin("java-test-fixtures") {
    for (variant in listOf("testFixturesApiElements", "testFixturesRuntimeElements")) {
        javaComponent.withVariantsFromConfiguration(configurations[variant]) { skip() }
    }
}

publishing.publications.create<MavenPublication>("library") { from(javaComponent) }

rootProject.tasks.named<Sync>("stageLibraries") {
    val metadata = "${project.name}-${project.version}.module"
    from(tasks.named("jar"))
    from(tasks.named("generateMetadataFileForLibraryPublication")) { rename { metadata } }
}
