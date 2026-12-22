package io.legado.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectSourcesTest {

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `app paths work from the module and repository and prefer the current directory`() {
        val main = temporary.newFolder("app", "src", "main")
        main.resolve("Source.kt").writeText("module")
        val path = "src/main/Source.kt"

        assertEquals("module", ProjectSources.app(path, temporary.root.resolve("app")))
        assertEquals("module", ProjectSources.app(path, temporary.root))

        temporary.newFolder("src", "main").resolve("Source.kt").writeText("local")
        assertEquals("local", ProjectSources.app(path, temporary.root))
    }

    @Test
    fun `repository paths work from nested directories and preserve line endings`() {
        val main = temporary.newFolder("app", "src", "main")
        val web = temporary.newFolder("modules", "web")
        web.resolve("Page.vue").writeText("one\r\ntwo")
        main.resolve("Source.kt").writeText("module")

        for (from in listOf(temporary.root, temporary.root.resolve("app"), main, web)) {
            assertEquals("one\r\ntwo", ProjectSources.repo("modules/web/Page.vue", from))
            assertEquals("module", ProjectSources.repo("app/src/main/Source.kt", from))
        }
    }

    @Test
    fun `missing files fail within the nearest repository`() {
        temporary.newFolder("app", "src", "main")
        temporary.newFile("api.md").writeText("outer")
        val main = temporary.newFolder("nested", "app", "src", "main")
        val nested = temporary.root.resolve("nested")

        val repoError = assertThrows(IllegalArgumentException::class.java) {
            ProjectSources.repo("api.md", main)
        }
        assertTrue(repoError.message.orEmpty().contains(nested.resolve("api.md").path))

        val appError = assertThrows(IllegalArgumentException::class.java) {
            ProjectSources.app("src/main/missing.kt", nested)
        }
        assertTrue(appError.message.orEmpty().contains("src/main/missing.kt"))
    }
}
