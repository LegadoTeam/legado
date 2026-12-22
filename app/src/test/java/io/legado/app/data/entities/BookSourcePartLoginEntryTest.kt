package io.legado.app.data.entities

import io.legado.app.ProjectSources
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourcePartLoginEntryTest {

    private val partSource =
        ProjectSources.app("src/main/java/io/legado/app/data/entities/BookSourcePart.kt")
    private val normalizedPartSource = partSource.replace(Regex("\\s+"), " ")
    private val databaseSource =
        ProjectSources.app("src/main/java/io/legado/app/data/AppDatabase.kt")

    @Test
    fun `login entry covers js form sources`() {
        assertTrue(
            normalizedPartSource.contains(
                "or (mainJs is not null and trim(mainJs) <> '' " +
                    "and loginUi is not null " +
                    "and replace(replace(replace(replace(loginUi, ' ', ''), char(9), ''), char(10), ''), char(13), '') " +
                    "not in ('', '[]'))) hasLoginUrl"
            )
        )
    }

    @Test
    fun `database view change has migration`() {
        val databaseVersion = Regex("""version = (\d+)""")
            .find(databaseSource)
            ?.groupValues
            ?.get(1)
            ?.toInt()
        assertTrue(requireNotNull(databaseVersion) >= 95)
        assertTrue(databaseSource.contains("AutoMigration(from = 94, to = 95)"))
    }
}
