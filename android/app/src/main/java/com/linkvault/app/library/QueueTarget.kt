package com.linkvault.app.library

import com.linkvault.app.attachment.PendingAttachment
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
    val payload = runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()
    fun field(name: String) = (payload?.get(name) as? JsonPrimitive)
        ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    return queueTarget(
        action = when (method) {
            "DELETE" -> "링크 삭제"
            "PATCH" -> "제목·메모 수정"
            else -> "새 링크 보관"
        },
        requestId = requestId,
        createdAt = createdAt,
        current = detail?.takeIf { it.id == itemId },
        item = items.firstOrNull { it.id == itemId },
        newTitle = field("title"),
        newUrl = field("url").takeIf { method == "POST" },
    )
}

internal fun PendingAttachment.queueTarget(
    items: List<LibraryItemSummary>,
    detail: LibraryItemDetail?,
): QueueTarget = queueTarget(
    action = "이미지 첨부",
    requestId = operationId,
    createdAt = createdAt,
    current = detail?.takeIf { it.id == itemId },
    item = items.firstOrNull { it.id == itemId },
)

private fun queueTarget(
    action: String,
    requestId: String,
    createdAt: Long,
    current: LibraryItemDetail?,
    item: LibraryItemSummary?,
    newTitle: String? = null,
    newUrl: String? = null,
): QueueTarget {
    val url = newUrl ?: current?.url ?: item?.url
    val address = url?.let { value ->
        runCatching {
            val uri = URI(value)
            val host = uri.rawAuthority?.substringAfterLast('@') ?: return@runCatching null
            host + uri.rawPath.orEmpty().removeSuffix("/")
        }.getOrNull()
    }
    val name = (newTitle ?: current?.displayTitle ?: item?.displayTitle)
        ?.takeUnless { it.isBlank() || it == url }
    return QueueTarget(
        action = action,
        title = name ?: address ?: "링크 요청 · ${requestId.take(8)}",
        address = address?.takeIf { name != null && it != name },
        time = queueTime.format(Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault())),
    )
}
