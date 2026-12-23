package com.nuvio.tv.core.topten

import android.content.Context
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TopTenStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `what was written comes back, for its own profile only`() = runBlocking {
        val store = TopTenStore(mockk<Context> { every { filesDir } returns folder.root })
        val value = StoredTopTen(
            "lists", 42L,
            CombinedTopTen(listOf(item("tt1", ContentType.SERIES)), listOf(item("tt2", ContentType.MOVIE)))
        )
        store.write(1, value)
        assertEquals(value, store.read(1))
        assertNull(store.read(2))
    }

    @Test
    fun `earlier days come back only for the same lists`() = runBlocking {
        val store = TopTenStore(mockk<Context> { every { filesDir } returns folder.root })
        val days = mapOf(java.time.LocalDate.of(2026, 12, 21) to mapOf("series:tt1" to 0.5))
        store.writeHistory(1, "lists", days)
        assertEquals(days, store.readHistory(1, "lists"))
        assertEquals(emptyMap<Any, Any>(), store.readHistory(1, "other lists"))
        assertEquals(emptyMap<Any, Any>(), store.readHistory(2, "lists"))
    }

    @Test
    fun `a damaged file counts as missing`() = runBlocking {
        folder.newFile("combined_top_ten_1.json").writeText("{")
        assertNull(TopTenStore(mockk<Context> { every { filesDir } returns folder.root }).read(1))
    }

    private fun item(id: String, type: ContentType) = MetaPreview(
        id = id, type = type, name = id, poster = "p", posterShape = PosterShape.POSTER,
        background = "b", logo = null, description = null, releaseInfo = "2026",
        imdbRating = 7.5f, genres = listOf("Drama")
    )
}
