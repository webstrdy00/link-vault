package com.linkvault.app.storage

import com.linkvault.app.library.LibraryActiveAsset
import com.linkvault.app.library.LibraryCategoryRef
import com.linkvault.app.library.LibraryItemDetail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ChangeBasisTest {
    private val itemId = "20000000-0000-0000-0000-000000000001"
    private val image = asset("30000000-0000-0000-0000-000000000001", ocrText = "글자")
    private val seen = LibraryItemDetail(
        id = itemId, version = 1, textRevision = 1, url = "https://example.com",
        userTitle = "제목", note = "메모", manualOverride = false, activeAsset = image,
    )

    /** What the server does by itself after a text or image change. */
    private val afterServerWork = seen.copy(
        version = 3, displayTitle = "가져온 제목", fetchedTitle = "가져온 제목",
        classificationState = "ready", categoryRefs = listOf(category("auto")),
    )

    @Test
    fun serverWorkDoesNotChangeWhatAnyChangeIsBasedOn() {
        val requests = listOf(
            Triple("PATCH", "/items/$itemId", """{"expected_version":1,"title":"새 제목","note":"새 메모"}"""),
            Triple("PATCH", "/items/$itemId", """{"expected_version":1,"category_ids":[]}"""),
            Triple("POST", "/items/$itemId/reclassify", """{"expected_version":1}"""),
            Triple("POST", "/items/$itemId/retry-metadata", """{"expected_version":1}"""),
            Triple("POST", "/items/$itemId/cue-dismiss", """{"expected_version":1,"text_revision":1}"""),
            Triple("DELETE", "/items/$itemId/assets/${image.id}", """{"expected_version":1}"""),
            Triple("PATCH", "/items/$itemId/assets/${image.id}/ocr", """{"expected_version":1,"ocr_state":"failed"}"""),
        )
        requests.forEach { (method, path, body) ->
            val basis = basis(method, path, body, seen)
            assertNotNull("$method $path", basis)
            assertEquals("$method $path", basis, basis(method, path, body, afterServerWork))
        }
        assertEquals(seen.imageBasis(), afterServerWork.imageBasis())
    }

    @Test
    fun anEditOnlyLooksAtTheFieldsItChanges() {
        val noteEdit = """{"expected_version":1,"note":"새 메모"}"""
        fun noteBasis(item: LibraryItemDetail) = basis("PATCH", "/items/$itemId", noteEdit, item)
        assertEquals(noteBasis(seen), noteBasis(seen.copy(userTitle = "다른 제목", activeAsset = null)))
        assertNotEquals(noteBasis(seen), noteBasis(seen.copy(note = "다른 기기의 메모")))
        assertNotEquals(noteBasis(seen), noteBasis(seen.copy(note = null)))

        val titleEdit = """{"expected_version":1,"title":null}"""
        fun titleBasis(item: LibraryItemDetail) = basis("PATCH", "/items/$itemId", titleEdit, item)
        assertEquals(titleBasis(seen), titleBasis(seen.copy(note = "다른 메모")))
        assertNotEquals(titleBasis(seen), titleBasis(seen.copy(userTitle = "다른 기기의 제목")))
    }

    @Test
    fun aCategoryChangeOnlyLooksAtCategoriesTheMemberChose() {
        val body = """{"expected_version":1,"category_ids":[]}"""
        fun categoryBasis(item: LibraryItemDetail) = basis("PATCH", "/items/$itemId", body, item)
        val first = category("manual", "50000000-0000-0000-0000-000000000001")
        val second = category("manual", "50000000-0000-0000-0000-000000000002")
        val chosen = seen.copy(manualOverride = true, categoryRefs = listOf(first, second))
        assertNotEquals(categoryBasis(seen), categoryBasis(chosen))
        assertNotEquals(categoryBasis(chosen), categoryBasis(chosen.copy(categoryRefs = listOf(first))))
        assertNotEquals(categoryBasis(seen), categoryBasis(seen.copy(manualOverride = true)))
        assertEquals(categoryBasis(chosen), categoryBasis(chosen.copy(categoryRefs = listOf(second, first))))
        assertNotEquals(
            basis("POST", "/items/$itemId/reclassify", """{"expected_version":1}""", seen),
            basis("POST", "/items/$itemId/reclassify", """{"expected_version":1}""", chosen),
        )
    }

    @Test
    fun imageChangesNeedTheSameImage() {
        val other = asset("30000000-0000-0000-0000-000000000002", ocrText = "글자")
        val path = "/items/$itemId/assets/${image.id}"
        listOf(seen.copy(activeAsset = null), seen.copy(activeAsset = other)).forEach { changed ->
            assertNotEquals(seen.imageBasis(), changed.imageBasis())
            assertNotEquals(basis("DELETE", path, "{}", seen), basis("DELETE", path, "{}", changed))
            assertNotEquals(basis("PATCH", "$path/ocr", "{}", seen), basis("PATCH", "$path/ocr", "{}", changed))
        }
        val corrected = seen.copy(activeAsset = image.copy(ocrText = "고친 글자"))
        assertEquals(basis("DELETE", path, "{}", seen), basis("DELETE", path, "{}", corrected))
        assertNotEquals(basis("PATCH", "$path/ocr", "{}", seen), basis("PATCH", "$path/ocr", "{}", corrected))
    }

    @Test
    fun aCueDismissalNeedsTheSameText() {
        val path = "/items/$itemId/cue-dismiss"
        assertNotEquals(basis("POST", path, "{}", seen), basis("POST", path, "{}", seen.copy(textRevision = 2)))
        assertNull(basis("POST", path, "{}", seen.copy(textRevision = null)))
    }

    @Test
    fun deletingALinkAndUnknownFieldsAlwaysAskTheMember() {
        assertNull(basis("DELETE", "/items/$itemId", """{"expected_version":1}""", seen))
        assertNull(basis("POST", "/items", """{"url":"https://example.com"}""", seen))
        assertNull(basis("PATCH", "/items/$itemId", """{"expected_version":1,"url":"https://example.org"}""", seen))
    }

    private fun basis(method: String, path: String, body: String, item: LibraryItemDetail) =
        changeBasis(method, path, Json.decodeFromString<JsonObject>(body), item)

    private fun category(origin: String, id: String = "50000000-0000-0000-0000-000000000009") =
        LibraryCategoryRef(id = id, name = "분류", origin = origin)

    private fun asset(id: String, ocrText: String?) = LibraryActiveAsset(
        id = id, objectPath = "owner/$itemId/$id", mimeType = "image/png", byteSize = 1,
        width = 1, height = 1, ocrText = ocrText,
    )
}
