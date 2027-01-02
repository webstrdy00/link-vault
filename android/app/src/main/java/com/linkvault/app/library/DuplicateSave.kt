package com.linkvault.app.library

import com.linkvault.app.storage.OutboxEntry
import com.linkvault.app.storage.OutboxState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val WEB_ADDRESS = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
private val WHITESPACE = Regex("""\s+""")

/**
 * Text sent for a link that was already in the library. The server keeps the existing link as it
 * is, so the finished request is the only place that still has this text.
 */
data class DuplicateSave(
    val requestId: String,
    val item: LibraryItemSummary,
    val newTitle: String?,
    val newNote: String?,
    val newSharedText: String?,
)

/** Null unless this request was a duplicate that carried text the existing link lacks. */
internal fun OutboxEntry.duplicateSaveOrNull(): DuplicateSave? = runCatching {
    if (method != "POST" || path != "/items" || state != OutboxState.SAVED) return null
    val response = Json.parseToJsonElement(resultJson ?: return null).jsonObject
    val result = parseLibrarySaveResponse(response)
    if (!result.duplicate) return null
    val existing = parseLibraryDetailResponse(response.getValue("item").jsonObject)
    val payload = Json.parseToJsonElement(payloadJson).jsonObject
    fun sent(key: String): String? =
        payload[key]?.jsonPrimitive?.contentOrNull?.takeUnless(String::isBlank)

    val existingTexts =
        listOf(existing.sharedText, existing.note, existing.userTitle, existing.displayTitle)
            .map { it.orEmpty().singleSpaced() }
    val duplicate = DuplicateSave(
        requestId = requestId,
        item = result.item,
        newTitle = sent("title")?.takeUnless { it == existing.userTitle || it == existing.displayTitle },
        newNote = sent("note")?.takeUnless { it in existing.note.orEmpty() },
        // Apps usually share the address with the text, and the address is already saved.
        newSharedText = sent("shared_text")?.takeUnless { text ->
            val words = text.replace(WEB_ADDRESS, " ").singleSpaced()
            existingTexts.any { words in it }
        },
    )
    duplicate.takeIf { it.newTitle != null || it.newNote != null || it.newSharedText != null }
}.getOrNull()

/** Fills the edit form of the existing link. Nothing changes until the user saves that form. */
internal fun DuplicateSave.editForm(current: LibraryItemDetail): LibraryEditForm = LibraryEditForm(
    title = newTitle ?: current.userTitle.orEmpty(),
    note = listOfNotNull(newNote, newSharedText).fold(current.note.orEmpty()) { note, added ->
        when {
            added in note -> note
            note.isBlank() -> added
            else -> "$note\n\n$added"
        }
    },
)

/** A queued request for the same link belongs to this form only when all of its text matches. */
internal fun OutboxEntry.isSaveOf(form: LibrarySaveForm): Boolean =
    form.initialUrl != null && method == "POST" && path == "/items" &&
        runCatching { Json.parseToJsonElement(payloadJson) }.getOrNull() == form.toPayload()

/** A new link goes on top. An existing one is updated where it is, because its saved time stays. */
internal fun List<LibraryItemSummary>.withSaved(result: LibrarySaveResult): List<LibraryItemSummary> =
    if (result.duplicate) {
        map { if (it.id == result.item.id) result.item else it }
    } else {
        listOf(result.item) + filterNot { it.id == result.item.id }
    }

private fun String.singleSpaced(): String = replace(WHITESPACE, " ").trim()
