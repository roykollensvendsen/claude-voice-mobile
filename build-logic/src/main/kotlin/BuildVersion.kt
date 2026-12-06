import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations

/**
 * #212: each build carries its own version, read from git when it is built, so the owner can tell
 * two builds apart under Settings, Apps, and the hub can in `agent_info`, which reports the name.
 * The code is the number of commits up to the one built, so a later build from main installs over
 * an earlier one. A copy without the whole history, or without git, gets the code 1 and says so in
 * its name.
 */
object BuildVersion {
    const val BASE = "0.0.1"

    /** What git said of the commit built; null where git gave no usable answer. */
    data class Git(val count: Int?, val sha: String?, val dirty: Boolean, val shallow: Boolean) : java.io.Serializable

    fun code(git: Git): Int = git.count?.takeUnless { git.shallow } ?: 1

    fun name(git: Git, plugins: List<String>): String {
        val marks = listOfNotNull("dirty".takeIf { git.dirty }, "shallow".takeIf { git.shallow })
        val commit = (listOf(git.sha ?: "unknown") + marks).joinToString("-")
        return "$BASE+$commit (${plugins.joinToString(",")})"
    }

    /**
     * The question whose answer says whether anything is not yet committed, new untracked files
     * included. It takes no optional lock, so configuring the build never rewrites `.git/index` or
     * takes `index.lock` while the owner runs git.
     */
    val STATUS = listOf("--no-optional-locks", "status", "--porcelain")

    /** Reads git's answers: `rev-list --count`, `rev-parse --short`, `--is-shallow-repository`, `status --porcelain`. */
    fun read(count: String?, sha: String?, shallow: String?, status: String?): Git = Git(
        count = count?.trim()?.toIntOrNull(),
        sha = sha?.trim()?.takeIf { it.isNotEmpty() },
        dirty = !status.isNullOrBlank(),
        shallow = shallow?.trim() == "true",
    )
}

/**
 * Asks git about the checkout at [Params.dir] when the build is configured. As a value source,
 * Gradle's configuration cache asks again on every build, so the version is never a stale one.
 */
abstract class GitFacts : ValueSource<BuildVersion.Git, GitFacts.Params> {
    interface Params : ValueSourceParameters {
        val dir: DirectoryProperty
    }

    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): BuildVersion.Git = BuildVersion.read(
        count = git("rev-list", "--count", "HEAD"),
        sha = git("rev-parse", "--short=7", "HEAD"),
        shallow = git("rev-parse", "--is-shallow-repository"),
        status = git(*BuildVersion.STATUS.toTypedArray()),
    )

    // Null when git is missing or fails, so the version says unknown rather than the build failing.
    private fun git(vararg arguments: String): String? = runCatching {
        val out = ByteArrayOutputStream()
        val result = exec.exec {
            workingDir = parameters.dir.get().asFile
            commandLine(listOf("git") + arguments)
            standardOutput = out
            errorOutput = ByteArrayOutputStream()
            isIgnoreExitValue = true
        }
        out.toString().takeIf { result.exitValue == 0 }
    }.getOrNull()
}
