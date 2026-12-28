import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

/**
 * `<epoch seconds> <id>` of the checked-out commit, the id ending in `-dirty` when a tracked file
 * differs; no value without Git or outside a repository. `--version` shows it instead of the clock,
 * so that archives stay byte-identical for the same commit.
 */
abstract class CommitInfo : ValueSource<String, CommitInfo.Parameters> {
    interface Parameters : ValueSourceParameters {
        val checkout: DirectoryProperty
    }

    override fun obtain(): String? {
        val time = git("log", "-1", "--format=%ct") ?: return null
        // A fixed length: Git otherwise picks one from the number of objects in the clone.
        val id = git("describe", "--always", "--dirty", "--abbrev=12", "--exclude=*") ?: return null
        return "$time $id"
    }

    private fun git(vararg arguments: String): String? =
        try {
            val process = ProcessBuilder("git", *arguments)
                .directory(parameters.checkout.get().asFile)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            output.takeIf { process.waitFor() == 0 && it.isNotEmpty() }
        } catch (_: java.io.IOException) {
            null
        }
}
