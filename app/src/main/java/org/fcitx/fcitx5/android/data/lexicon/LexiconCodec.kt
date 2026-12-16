/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.lexicon

import org.fcitx.fcitx5.android.sync.SyncProtocol
import kotlin.math.max

/**
 * Pure-JVM codec & merge helpers for PROTOCOL.md §6 LexiconDelta <-> libime text format.
 */
object LexiconCodec {

    private val whitespaceRegex = Regex("\\s+")

    /**
     * Converts libime apostrophe-separated syllables ("ren'gong'zhi'neng")
     * to canonical PROTOCOL.md space-separated lowercase syllables ("ren gong zhi neng").
     */
    fun apostropheToSpace(code: String): String =
        code.replace('\'', ' ')
            .trim()
            .lowercase()
            .split(whitespaceRegex)
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    /**
     * Converts canonical space-separated syllables ("ren gong zhi neng")
     * to libime apostrophe-separated syllables ("ren'gong'zhi'neng").
     */
    fun spaceToApostrophe(code: String): String =
        apostropheToSpace(code).replace(' ', '\'')

    fun parseLibimeText(
        raw: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<SyncProtocol.LexiconEntryDto> {
        val out = mutableListOf<SyncProtocol.LexiconEntryDto>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = if ('\t' in trimmed) {
                trimmed.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                trimmed.split(whitespaceRegex)
            }
            if (parts.size < 2) continue
            val word = parts[0]
            val code = apostropheToSpace(parts[1])
            if (word.isEmpty() || code.isEmpty()) continue
            val freq = if (parts.size >= 3) {
                val intVal = parts[2].toIntOrNull()
                if (intVal != null && intVal >= 1) intVal else 1
            } else {
                1
            }
            out.add(
                SyncProtocol.LexiconEntryDto(
                    word = word,
                    code = code,
                    freq = freq,
                    updatedMs = nowMs,
                    deleted = false
                )
            )
        }
        return out
    }

    fun formatLibimeText(entries: List<SyncProtocol.LexiconEntryDto>): String = buildString {
        for (entry in entries) {
            if (entry.deleted || entry.word.isBlank()) continue
            val libimeCode = spaceToApostrophe(entry.code)
            if (libimeCode.isEmpty()) continue
            append(entry.word)
            append('\t')
            append(libimeCode)
            append('\t')
            append("0.0")
            append('\n')
        }
    }

    fun parseNeutralTsv(
        raw: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<SyncProtocol.LexiconEntryDto> {
        val out = mutableListOf<SyncProtocol.LexiconEntryDto>()
        for (line in raw.lineSequence()) {
            val clean = line.trimEnd('\r', '\n')
            val trimmed = clean.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = clean.split('\t')
            if (parts.size < 2) continue
            val word = parts[0].trim()
            val code = apostropheToSpace(parts[1])
            if (word.isEmpty() || code.isEmpty()) continue
            val freq = parts.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            out.add(
                SyncProtocol.LexiconEntryDto(
                    word = word,
                    code = code,
                    freq = freq,
                    updatedMs = nowMs,
                    deleted = false
                )
            )
        }
        return out
    }

    fun formatNeutralTsv(entries: List<SyncProtocol.LexiconEntryDto>): String = buildString {
        entries.asSequence()
            .filter { !it.deleted && it.word.isNotBlank() && it.code.isNotBlank() }
            .map { it.copy(code = apostropheToSpace(it.code), freq = it.freq.coerceAtLeast(1)) }
            .filter { it.code.isNotEmpty() }
            .sortedWith(compareByDescending<SyncProtocol.LexiconEntryDto> { it.freq }.thenBy { it.word }.thenBy { it.code })
            .forEach { e ->
                append(e.word)
                append('\t')
                append(e.code)
                append('\t')
                append(e.freq)
                append('\n')
            }
    }

    /**
     * PROTOCOL.md §6.2 merge rule:
     * Keyed by (word, code). Higher updated_ms wins for deleted tombstones;
     * for active entries, freq = max(local.freq, remote.freq) (>= 1) and updated_ms = max.
     */
    fun mergeEntries(
        local: List<SyncProtocol.LexiconEntryDto>,
        remote: List<SyncProtocol.LexiconEntryDto>
    ): List<SyncProtocol.LexiconEntryDto> {
        val map = LinkedHashMap<Pair<String, String>, SyncProtocol.LexiconEntryDto>(local.size + remote.size)

        fun applyOne(raw: SyncProtocol.LexiconEntryDto) {
            val word = raw.word.trim()
            val code = apostropheToSpace(raw.code)
            if (word.isEmpty() || code.isEmpty()) return
            val entry = raw.copy(word = word, code = code, freq = raw.freq.coerceAtLeast(1))
            val key = word to code
            val existing = map[key]
            if (existing == null) {
                map[key] = entry
                return
            }
            if (existing.deleted || entry.deleted) {
                if (entry.updatedMs > existing.updatedMs) {
                    map[key] = entry
                } else if (entry.updatedMs == existing.updatedMs && !entry.deleted && existing.deleted) {
                    map[key] = entry
                }
            } else {
                map[key] = entry.copy(
                    freq = max(existing.freq, entry.freq).coerceAtLeast(1),
                    updatedMs = max(existing.updatedMs, entry.updatedMs),
                    deleted = false
                )
            }
        }

        for (e in local) applyOne(e)
        for (e in remote) applyOne(e)

        return map.values.sortedWith(
            compareByDescending<SyncProtocol.LexiconEntryDto> { it.freq }.thenBy { it.word }.thenBy { it.code }
        )
    }
}
