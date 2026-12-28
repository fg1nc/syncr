import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

/** A development install points into a checkout. Never take over a package manager's launcher. */
abstract class DevLaunchers : DefaultTask() {
    @get:Internal abstract val binDir: DirectoryProperty
    @get:Internal abstract val checkout: DirectoryProperty
    @get:Internal abstract val nativeCli: Property<Boolean>
    @get:Internal abstract val remove: Property<Boolean>

    @TaskAction
    fun update() {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val dir = binDir.get().asFile.toPath()
        val marker = "@rem syncr devInstall"
        val script = "syncr-cli/build/install/syncr/bin/syncr"
        val image = "syncr-cli/build/native/nativeCompile/syncrn"
        val link = dir.resolve(if (windows) "syncr.cmd" else "syncr")
        val managed = when {
            windows -> Files.isRegularFile(link, NOFOLLOW_LINKS) && link.toFile().useLines { it.firstOrNull() == marker }
            !Files.isSymbolicLink(link) -> false
            else -> Files.readSymbolicLink(link).let { it.endsWith(script) || it.endsWith(image) }
        }
        if (remove.get()) {
            if (managed) {
                Files.delete(link)
                logger.lifecycle("Removed $link")
            }
            return
        }
        val name = if (nativeCli.get()) image + (if (windows) ".exe" else "") else script + (if (windows) ".bat" else "")
        val target = checkout.get().asFile.toPath().resolve(name)
        check(Files.isExecutable(target)) { "Missing development launcher $name" }
        check(managed || !Files.exists(link, NOFOLLOW_LINKS)) {
            "$link already exists. Choose another directory with -PbinDir."
        }
        Files.createDirectories(dir)
        if (managed) Files.delete(link)
        if (windows) {
            val escaped = target.toString().replace("%", "%%")
            Files.writeString(link, "$marker\r\n@\"$escaped\" %*\r\n", java.nio.file.StandardOpenOption.CREATE_NEW)
        } else {
            Files.createSymbolicLink(link, target)
        }
        logger.lifecycle("$link -> $target")
        if (System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator)
                .none { Path.of(it).toAbsolutePath().normalize() == dir }) {
            logger.warn("Add $dir to PATH to use the development launcher")
        }
    }
}
