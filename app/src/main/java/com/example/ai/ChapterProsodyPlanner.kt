package com.example.ai

import com.example.data.ProsodySegmentEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Option 4: Plans and parses chapter-level prosody analysis in compact batches so a whole chapter
 * requires ~1–2 AI calls instead of one call per paragraph.
 */
object ChapterProsodyPlanner {
    const val DEFAULT_MAX_CHARS = 8_000
    const val DEFAULT_MAX_PARAGRAPHS = 25

    data class ProsodyBatch(
        val items: List<IndexedValue<String>>
    )

    fun batchParagraphs(
        paragraphs: List<String>,
        maxChars: Int = DEFAULT_MAX_CHARS,
        maxParagraphs: Int = DEFAULT_MAX_PARAGRAPHS
    ): List<ProsodyBatch> {
        if (paragraphs.isEmpty()) return emptyList()
        val batches = mutableListOf<ProsodyBatch>()
        val current = mutableListOf<IndexedValue<String>>()
        var currentChars = 0

        for ((idx, raw) in paragraphs.withIndex()) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val wouldExceedChars = current.isNotEmpty() && currentChars + clean.length > maxChars
            val wouldExceedCount = current.size >= maxParagraphs
            if (wouldExceedChars || wouldExceedCount) {
                batches.add(ProsodyBatch(current.toList()))
                current.clear()
                currentChars = 0
            }
            current.add(IndexedValue(idx, clean))
            currentChars += clean.length
        }

        if (current.isNotEmpty()) {
            batches.add(ProsodyBatch(current.toList()))
        }
        return batches
    }

    fun buildBatchPrompt(
        chapterTitle: String,
        batch: ProsodyBatch,
        previousEmotion: String?,
        enabledTones: Set<String>
    ): String {
        val allowedTones = TonePolicy.normalizeEnabled(enabledTones)
        val payload = JSONArray()
        for (item in batch.items) {
            payload.put(
                JSONObject().apply {
                    put("paragraphIndex", item.index)
                    put("text", item.value)
                }
            )
        }
        return buildString {
            append("Chapter: ").append(chapterTitle.ifBlank { "Untitled Chapter" }).append('\n')
            append("Allowed emotional tones: ").append(allowedTones.joinToString(", ")).append('\n')
            append("Avoid harsh, angry, or attacking directions; keep suspenseful passages poised and listener-friendly.\n")
            if (!previousEmotion.isNullOrBlank()) {
                append("Previous paragraph emotion: ").append(previousEmotion).append('\n')
            }
            append("Direct EVERY paragraph below and return one object per paragraphIndex in `segments`, preserving every word verbatim inside `taggedScript`.\n")
            append(payload.toString())
        }
    }

    fun parseBatchResponse(
        bookId: Long,
        chapterIndex: Int,
        batch: ProsodyBatch,
        rawOutput: String,
        enabledTones: Set<String>,
        existingByIndex: Map<Int, ProsodySegmentEntity> = emptyMap()
    ): List<ProsodySegmentEntity> {
        val allowedTones = TonePolicy.normalizeEnabled(enabledTones)
        val parsedByIndex = mutableMapOf<Int, ProsodySegmentEntity>()
        val cleanJson = GeminiAiSupport.stripJsonCodeFences(rawOutput)

        val root = runCatching { JSONObject(cleanJson) }.getOrNull()
        val arr = root?.optJSONArray("segments") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val pIdx = obj.optInt("paragraphIndex", -1)
            val sourceItem = batch.items.firstOrNull { it.index == pIdx } ?: continue
            val existing = existingByIndex[pIdx]

            val weightedList = mutableListOf<String>()
            val weightedArr = obj.optJSONArray("weightedPhrases") ?: JSONArray()
            for (j in 0 until weightedArr.length()) {
                val phrase = weightedArr.optString(j).trim()
                if (phrase.isNotBlank()) weightedList.add(phrase)
            }

            val rawEntity = ProsodySegmentEntity(
                bookId = bookId,
                chapterIndex = chapterIndex,
                paragraphIndex = pIdx,
                emotion = obj.optString("emotion", "Reflective").ifBlank { "Reflective" },
                intensity = obj.optDouble("intensity", 0.55).toFloat().coerceIn(0.25f, 0.92f),
                weightedPhrasesJson = JSONArray(weightedList).toString(),
                rateMultiplier = obj.optDouble("rateMultiplier", 1.0).toFloat().coerceIn(0.84f, 1.14f),
                pitchOffset = obj.optDouble("pitchOffset", 0.0).toFloat().coerceIn(-0.10f, 0.10f),
                pauseBeforeMs = obj.optInt("pauseBeforeMs", 220).coerceIn(80, 700),
                pauseAfterMs = obj.optInt("pauseAfterMs", 460).coerceIn(220, 1000),
                deliveryNote = obj.optString("deliveryNote", "Balanced literary delivery").trim(),
                taggedScript = obj.optString("taggedScript", sourceItem.value).ifBlank { sourceItem.value },
                cachedAudioPath = existing?.cachedAudioPath,
                cachedVoiceId = existing?.cachedVoiceId,
                source = "AI"
            )
            parsedByIndex[pIdx] = TonePolicy.sanitizeProsody(rawEntity, allowedTones)
        }

        return batch.items.map { item ->
            parsedByIndex[item.index] ?: run {
                val existing = existingByIndex[item.index]
                val fallback = HeuristicProsodyAnalyzer.analyze(
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    paragraphIndex = item.index,
                    text = item.value,
                    enabledTones = allowedTones
                ).copy(
                    cachedAudioPath = existing?.cachedAudioPath,
                    cachedVoiceId = existing?.cachedVoiceId
                )
                TonePolicy.sanitizeProsody(fallback, allowedTones)
            }
        }
    }
}
