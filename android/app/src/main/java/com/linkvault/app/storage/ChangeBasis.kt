package com.linkvault.app.storage

import com.linkvault.app.library.LibraryItemDetail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The values that a queued change replaces, as the member saw them in [seen].
 *
 * Every other queued change and the server's own classification raise the item version, so a version
 * conflict alone does not mean that two changes clash. They clash only when this basis differs in the
 * latest item. Null means that the member decides about every conflict of this request.
 */
internal fun changeBasis(
    method: String,
    path: String,
    payload: JsonObject,
    seen: LibraryItemDetail,
): String? = when (parseOutboxRoute(method, path)) {
    is OutboxRoute.PatchItem -> buildJsonObject {
        (payload.keys - EXPECTED_VERSION).forEach { field ->
            when (field) {
                "title" -> put(field, seen.userTitle)
                "note" -> put(field, seen.note)
                "category_ids" -> put(field, seen.chosenCategories())
                else -> return null
            }
        }
    }.toString()
    is OutboxRoute.Reclassify -> seen.chosenCategories().toString()
    is OutboxRoute.DismissCue -> seen.textRevision?.toString()
    is OutboxRoute.RetryMetadata -> "metadata"
    is OutboxRoute.DeleteAsset -> seen.imageBasis()
    is OutboxRoute.UpdateOcr -> "${seen.imageBasis()} ${seen.activeAsset?.ocrText}"
    else -> null
}

/** An image upload replaces only the active image. */
internal fun LibraryItemDetail.imageBasis(): String = activeAsset?.id ?: "none"

/** Automatic categories may change at any time; only the member's own choice counts. */
private fun LibraryItemDetail.chosenCategories(): JsonElement =
    if (manualOverride == true) {
        JsonArray(categoryRefs.mapNotNull { it.id }.sorted().map(::JsonPrimitive))
    } else {
        JsonNull
    }

internal fun JsonObject.expectedVersionOrNull(): Long? =
    (this[EXPECTED_VERSION] as? JsonPrimitive)?.longOrNull

internal const val EXPECTED_VERSION = "expected_version"
