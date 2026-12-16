/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.quickphrase

import org.fcitx.fcitx5.android.sync.SyncProtocol
import java.util.UUID

data class QuickPhraseRecord(
    val id: String,
    val group: String,
    val code: String,
    val phrase: String,
    val updatedMs: Long,
    val deleted: Boolean = false
) {
    fun toDto() = SyncProtocol.QuickPhraseEntryDto(
        id = id,
        group = group,
        code = code,
        phrase = phrase,
        updatedMs = updatedMs,
        deleted = deleted
    )

    companion object {
        fun fromDto(
            dto: SyncProtocol.QuickPhraseEntryDto,
            nowMs: Long = System.currentTimeMillis()
        ): QuickPhraseRecord {
            return QuickPhraseRecord(
                id = dto.id.ifBlank { UUID.randomUUID().toString() },
                group = dto.group.ifBlank { "默认" },
                code = dto.code.trim(),
                phrase = dto.phrase,
                updatedMs = if (dto.updatedMs > 0L) dto.updatedMs else nowMs,
                deleted = dto.deleted
            )
        }
    }
}

object QuickPhraseMerge {

    private fun fallbackKey(r: QuickPhraseRecord): String =
        "${r.group}\u0000${r.code.trim()}\u0000${r.phrase}"

    /**
     * Merges [remote] into [local] using PROTOCOL.md §7 LWW semantics:
     * keyed by `id` (with fallback `(group, code, phrase)`), highest `updated_ms` wins.
     */
    fun merge(
        local: List<QuickPhraseRecord>,
        remote: List<QuickPhraseRecord>
    ): List<QuickPhraseRecord> {
        val byId = LinkedHashMap<String, QuickPhraseRecord>(local.size + remote.size)
        val fallbackToId = HashMap<String, String>(local.size + remote.size)

        fun insertRecord(rec: QuickPhraseRecord) {
            val normalized = rec.copy(
                group = rec.group.ifBlank { "默认" },
                code = rec.code.trim()
            )
            val fb = fallbackKey(normalized)
            val targetId = when {
                normalized.id.isNotBlank() && byId.containsKey(normalized.id) -> normalized.id
                fallbackToId.containsKey(fb) -> fallbackToId.getValue(fb)
                normalized.id.isNotBlank() -> normalized.id
                else -> UUID.nameUUIDFromBytes(fb.toByteArray(Charsets.UTF_8)).toString()
            }
            val candidate = if (normalized.id == targetId) normalized else normalized.copy(id = targetId)
            val existing = byId[targetId]
            if (existing == null || candidate.updatedMs > existing.updatedMs) {
                byId[targetId] = candidate
                fallbackToId[fb] = targetId
            }
        }

        for (r in local) insertRecord(r)
        for (r in remote) insertRecord(r)

        return byId.values.sortedWith(
            compareBy<QuickPhraseRecord> { it.group }.thenBy { it.code }.thenByDescending { it.updatedMs }
        )
    }

    fun encodeSyncJson(entries: List<QuickPhraseRecord>, sentMs: Long = System.currentTimeMillis()): String {
        val payload = SyncProtocol.QuickPhraseSyncPayload(
            version = 1,
            sentMs = sentMs,
            entries = entries.map { it.toDto() }
        )
        return SyncProtocol.json.encodeToString(SyncProtocol.QuickPhraseSyncPayload.serializer(), payload)
    }

    fun decodeSyncJson(rawJson: String, nowMs: Long = System.currentTimeMillis()): List<QuickPhraseRecord> {
        val payload = SyncProtocol.json.decodeFromString(SyncProtocol.QuickPhraseSyncPayload.serializer(), rawJson)
        return payload.entries.map { QuickPhraseRecord.fromDto(it, nowMs) }
    }
}
