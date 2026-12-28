// A module that other projects may depend on, published to Maven Central as
// io.fginc.syncr:<module>. See "Publishing the libraries" in docs/DISTRIBUTION.md.
//
//   ./gradlew stageLibraries    # every library, with sources, Javadoc and checksums, in build/maven
//
// Set ORG_GRADLE_PROJECT_signingKey (ASCII-armored private key) and ORG_GRADLE_PROJECT_signingPassword
// to sign them. Maven Central refuses unsigned files. Without a key the files are staged unsigned.

plugins {
    id("syncr.java-conventions")
    `maven-publish`
    signing
}

tasks.withType<Jar>().configureEach {
    from(rootProject.layout.projectDirectory.files("LICENSE", "NOTICE")) { into("META-INF") }
}

val javadocJar = tasks.register<Jar>("javadocJar") {
    archiveClassifier = "javadoc"
    from(tasks.named("javadoc"))
}

tasks.named<Javadoc>("javadoc") {
    (options as StandardJavadocDocletOptions).addBooleanOption("Xdoclint:none", true)
}

// The test servers of a storage module are for this build only.
val javaComponent = components["java"] as AdhocComponentWithVariants
pluginManager.withPlugin("java-test-fixtures") {
    for (variant in listOf("testFixturesApiElements", "testFixturesRuntimeElements")) {
        javaComponent.withVariantsFromConfiguration(configurations[variant]) { skip() }
    }
}

val library = publishing.publications.create<MavenPublication>("library") {
    from(javaComponent)
    artifact(javadocJar)
    pom {
        name = "${project.group}:${project.name}"
        description = provider { project.description ?: error("${project.path} is published and needs a description") }
        url = "https://github.com/fg1nc/syncr"
        licenses {
            license {
                name = "Apache-2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
            }
        }
        developers {
            developer {
                id = "fg1nc"
                name = "fg1nc"
                url = "https://github.com/fg1nc"
            }
        }
        scm {
            connection = "scm:git:https://github.com/fg1nc/syncr.git"
            developerConnection = "scm:git:ssh://git@github.com/fg1nc/syncr.git"
            url = "https://github.com/fg1nc/syncr"
        }
    }
}

publishing {
    repositories {
        maven {
            name = "staging"
            url = uri(rootProject.layout.buildDirectory.dir("maven"))
        }
    }
}

signing {
    val key = providers.gradleProperty("signingKey").orNull
    isRequired = key != null
    if (key != null) {
        useInMemoryPgpKeys(key, providers.gradleProperty("signingPassword").orNull)
        sign(library)
    }
}
