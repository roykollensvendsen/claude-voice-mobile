import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** #212: each build carries its own version, read from git when it is built. */
class BuildVersionTest {
    private val clean = BuildVersion.Git(count = 312, sha = "a48327b", dirty = false, shallow = false)

    @Test
    fun `the version code is the number of commits up to the one built`() {
        assertEquals(312, BuildVersion.code(clean))
    }

    @Test
    fun `the version name gives the base, the commit and the plugins the build took`() {
        assertEquals("0.0.1+a48327b (status,sms,sms_send)", BuildVersion.name(clean, listOf("status", "sms", "sms_send")))
    }

    @Test
    fun `a build with changes not yet committed says so in its name`() {
        assertEquals("0.0.1+a48327b-dirty (status)", BuildVersion.name(clean.copy(dirty = true), listOf("status")))
    }

    @Test
    fun `a shallow copy counts too few commits, so its code is 1 and its name says shallow`() {
        val shallow = clean.copy(count = 1, shallow = true)
        assertEquals(1, BuildVersion.code(shallow))
        assertEquals("0.0.1+a48327b-shallow (status)", BuildVersion.name(shallow, listOf("status")))
    }

    @Test
    fun `without git the code is 1 and the name says the commit is unknown`() {
        val none = BuildVersion.Git(count = null, sha = null, dirty = false, shallow = false)
        assertEquals(1, BuildVersion.code(none))
        assertEquals("0.0.1+unknown (status)", BuildVersion.name(none, listOf("status")))
    }

    @Test
    fun `git's answers are read as a count, a short commit, whether it is shallow and whether anything changed`() {
        assertEquals(clean, BuildVersion.read(count = "312\n", sha = "a48327b\n", shallow = "false\n", status = ""))
        assertEquals(
            clean.copy(dirty = true, shallow = true),
            BuildVersion.read(count = "312", sha = "a48327b", shallow = "true", status = " M app/build.gradle.kts\n"),
        )
    }

    @Test
    fun `asking whether anything changed never locks or rewrites the owner's git index`() {
        // Plain `git status` may refresh .git/index and take index.lock, and so clash with the
        // owner's own git command while the build is configured (#214, f1).
        assertEquals(listOf("--no-optional-locks", "status", "--porcelain"), BuildVersion.STATUS)
    }

    @Test
    fun `an answer git did not give is read as unknown, never as a number it made up`() {
        assertEquals(
            BuildVersion.Git(count = null, sha = null, dirty = false, shallow = false),
            BuildVersion.read(count = null, sha = "", shallow = null, status = null),
        )
        assertEquals(null, BuildVersion.read(count = "many", sha = "a48327b", shallow = "false", status = "").count)
    }
}
