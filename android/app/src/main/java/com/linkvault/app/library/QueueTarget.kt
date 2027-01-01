package com.linkvault.app.library

import com.linkvault.app.storage.OutboxEntry
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class QueueTarget(
    val action: String,
    val title: String,
    val address: String?,
    val time: String,
)

private val queueTime = DateTimeFormatter.ofPattern("MM.dd HH:mm:ss")

/** Never show raw request bodies, credentials, query strings or fragments in queue cards. */
internal fun OutboxEntry.queueTarget(
    items: List<LibraryItemSummary>,
    detail: LibraryItemDetail?,
): QueueTarget {
    val itemId = path.removePrefix("/items/")
    val current = detail?.takeIf { it.id == itemId }
    val item = items.firstOrNull { it.id == itemId }
    val payload = runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()
    fun field(name: String) = (payload?.get(name) as? JsonPrimitive)
        ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    val url = if (method == "POST") field("url") else current?.url ?: item?.url
    val address = url?.let { value ->
        runCatching {
            val uri = URI(value)
            val host = uri.rawAuthority?.substringAfterLast('@') ?: return@runCatching null
            host + uri.rawPath.orEmpty().removeSuffix("/")
        }.getOrNull()
    }
    val name = (field("title") ?: current?.displayTitle ?: item?.displayTitle)
        ?.takeUnless { it.isBlank() || it == url }
    return QueueTarget(
        action = when (method) {
            "DELETE" -> "링크 삭제"
            "PATCH" -> "제목·메모 수정"
            else -> "새 링크 보관"
        },
        title = name ?: address ?: "링크 요청 · ${requestId.take(8)}",
        address = address?.takeIf { name != null && it != name },
        time = queueTime.format(Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault())),
    )
}
