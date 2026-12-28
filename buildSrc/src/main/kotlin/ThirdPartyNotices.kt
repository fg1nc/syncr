import java.io.File
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** The third-party libraries of a runtime classpath, each as group:name:version:filename. */
fun thirdPartyLibraries(artifacts: Provider<Set<ResolvedArtifactResult>>): Provider<List<String>> =
    artifacts.map { resolved ->
        resolved.mapNotNull { artifact ->
            (artifact.id.componentIdentifier as? ModuleComponentIdentifier)
                ?.let { "${it.group}:${it.module}:${it.version}:${artifact.file.name}" }
        }
    }

/** One line of gradle/third-party/components.txt. */
class ThirdPartyComponent(val license: String, val source: String, val text: String)

fun readThirdPartyComponents(table: File): Map<String, ThirdPartyComponent> {
    val components = linkedMapOf<String, ThirdPartyComponent>()
    table.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
        val fields = line.split('|').map(String::trim)
        require(fields.size == 4 && fields.none(String::isEmpty)) { "Expected four fields in $table: $line" }
        require(components.put(fields[0], ThirdPartyComponent(fields[1], fields[2], fields[3])) == null) {
            "${fields[0]} is listed twice in $table"
        }
    }
    return components
}

/**
 * Writes the notices to ship with a package: the license and the source of every library, then each
 * license text once. Fails when a library has no line in the table or no license text.
 * Set [nativeImageJdk] for a package that holds a native image, which contains parts of that JDK.
 */
abstract class GenerateThirdPartyNotices : DefaultTask() {
    @get:Input abstract val libraries: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val jars: ConfigurableFileCollection

    /** components.txt and the license texts it names. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val table: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val apacheLicense: RegularFileProperty

    /** The GraalVM that compiled the image. */
    @get:Internal abstract val nativeImageJdk: DirectoryProperty

    /** Its identity, so that another GraalVM makes the notices out of date. */
    @get:Input
    @get:Optional
    abstract val nativeImageRelease: Property<String>

    @get:OutputFile abstract val notices: RegularFileProperty

    private val texts = linkedMapOf<String, MutableList<String>>()

    @TaskAction
    fun generate() {
        texts.clear()
        val directory = table.get().asFile
        val known = readThirdPartyComponents(directory.resolve("components.txt"))
        val byName = jars.files.associateBy(File::getName)
        val body = StringBuilder()
        libraries.get().sorted().forEach { library ->
            val (group, name, version, filename) = library.split(':', limit = 4)
            val component = requireNotNull(known["$group:$name"]) {
                "$group:$name is shipped but has no line in gradle/third-party/components.txt. Check its license, then add it."
            }
            val embedded = legalFiles(byName.getValue(filename))
            val licenses = when (component.text) {
                "jar" -> embedded.filterKeys { !it.startsWith("NOTICE") }.values.toList()
                "Apache-2.0.txt" -> listOf(apacheLicense.get().asFile.readText())
                else -> listOf(directory.resolve(component.text).readText())
            }
            require(licenses.isNotEmpty()) { "$filename carries no license; name its text in components.txt" }
            licenses.forEach { remember(it, "$group:$name") }
            body.append("$group:$name $version\n")
            body.append("  License: ${component.license}\n")
            body.append("  Source:  ${component.source.replace("{version}", version)}\n")
            embedded.filterKeys { it.startsWith("NOTICE") }.values.forEach { body.append(indent(it)) }
            body.append('\n')
        }
        if (nativeImageJdk.isPresent) body.append(nativeImage(nativeImageJdk.get().asFile))
        val output = StringBuilder(
            """
            |Third-party software in this package
            |
            |syncr itself is covered by the LICENSE and NOTICE files. This package also contains the
            |software below, under its own licenses. The full texts follow the list.
            |
            |
            """.trimMargin(),
        )
        output.append(body)
        texts.forEach { (text, users) ->
            output.append("=".repeat(80)).append('\n')
            output.append(users.distinct().joinToString(", ").chunkedWords(78)).append('\n')
            output.append("=".repeat(80)).append("\n\n").append(text).append("\n\n")
        }
        notices.get().asFile.apply { parentFile.mkdirs(); writeText(output.toString()) }
    }

    /** The native image holds the Java runtime and native libraries of the JDK that compiled it. */
    private fun nativeImage(home: File): String {
        val release = home.resolve("release").readLines()
            .first { it.startsWith("GRAALVM_VERSION=") }.substringAfter('=').trim('"')
        val name = "GraalVM Community Edition $release"
        listOf("LICENSE_NATIVEIMAGE.txt", "LICENSE.txt", "THIRD_PARTY_LICENSE.txt").forEach { file ->
            val text = home.resolve(file)
            require(text.isFile) { "$text is missing. Build native packages with GraalVM Community Edition." }
            remember(text.readText(), "$name ($file)")
        }
        val legal = home.resolve("legal").walkTopDown().filter(File::isFile)
            .sortedBy { it.relativeTo(home).invariantSeparatorsPath }.toList()
        require(legal.isNotEmpty()) { "$home has no legal directory" }
        // Every module repeats the same license files. The text decides, not the name.
        legal.forEach { remember(it.readText(), "OpenJDK in $name (${it.name})") }
        return """
            |$name and OpenJDK
            |  License: GPL-2.0-only WITH Classpath-exception-2.0
            |  Source:  https://github.com/oracle/graal/tree/vm-$release
            |           https://github.com/graalvm/labs-openjdk
            |  The syncr program is a native image and contains parts of their runtime.
            |
            |
        """.trimMargin()
    }

    private fun remember(text: String, user: String) {
        val normalized = text.replace("\r\n", "\n").trim('\n')
        texts.getOrPut(normalized) { mutableListOf() }.add(user)
    }

    /** License and notice files at the root or in META-INF, by upper-case name. */
    private fun legalFiles(jar: File): Map<String, String> = ZipFile(jar).use { zip ->
        zip.entries().asSequence()
            .filter { LEGAL.matches(it.name) }
            .sortedBy { it.name }
            .associate { entry ->
                entry.name.substringAfterLast('/').uppercase() to
                    zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
            }
    }

    private fun indent(text: String): String =
        text.replace("\r\n", "\n").trim().lines().joinToString("\n", "", "\n") { if (it.isBlank()) "  |" else "  | $it" }

    private fun String.chunkedWords(width: Int): String {
        val lines = mutableListOf(StringBuilder())
        split(' ').forEach { word ->
            if (lines.last().isNotEmpty() && lines.last().length + 1 + word.length > width) lines.add(StringBuilder())
            if (lines.last().isNotEmpty()) lines.last().append(' ')
            lines.last().append(word)
        }
        return lines.joinToString("\n")
    }

    private companion object {
        val LEGAL = Regex("(META-INF/)?(LICEN[CS]E|NOTICE|COPYING)(\\.(txt|md))?", RegexOption.IGNORE_CASE)
    }
}
