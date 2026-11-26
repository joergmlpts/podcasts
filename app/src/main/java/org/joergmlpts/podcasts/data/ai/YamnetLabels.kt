package org.joergmlpts.podcasts.data.ai

import android.content.Context
import org.json.JSONObject

/**
 * YAMNet's AudioSet label map.
 *
 * Label *indices* are resolved by display name rather than hard-coded, because different YAMNet
 * exports order their classes differently. If a label is missing from the map it is simply not
 * part of the corresponding index set instead of throwing.
 */
class YamnetLabels private constructor(
    val displayNameById: List<String>,
    val speechIndices: IntArray,
    val musicIndices: IntArray,
) {
    /** Number of score slots the model is expected to return. */
    val classCount: Int get() = displayNameById.size

    fun displayName(index: Int): String = displayNameById.getOrElse(index) { "" }

    companion object {
        const val ASSET_NAME = "yamnet_labels.json"

        private val SPEECH_NAMES = setOf(
            "Speech",
            "Child speech",
            "Conversation",
            "Narration",
            "Babbling",
            "Speech synthesizer",
        )

        /** Names that mean "music" but do not literally contain the word, so they must be listed. */
        private val MUSIC_NAMES = setOf(
            "Music",
            "Musical instrument",
            "Orchestra",
            "Singing",
            "Child singing",
            "Synthetic singing",
            "Choir",
            "Chant",
            "Song",
            "Jingle",
        )

        fun fromAsset(context: Context, assetName: String = ASSET_NAME): YamnetLabels =
            context.assets.open(assetName).bufferedReader().use { reader ->
                parse(reader.readText())
            }

        /** Parses the JSON object form `{"0": "Speech", "1": "Child speech", ...}`. */
        fun parse(labelJson: String): YamnetLabels {
            val json = JSONObject(labelJson)
            val names = ArrayList<String>(json.length())
            for (index in 0 until json.length()) {
                names.add(json.optString(index.toString(), ""))
            }

            val speech = ArrayList<Int>()
            val music = ArrayList<Int>()
            names.forEachIndexed { index, name ->
                val normalised = name.trim()
                when {
                    SPEECH_NAMES.contains(normalised) -> speech.add(index)
                    MUSIC_NAMES.contains(normalised) ||
                        normalised.contains("music", ignoreCase = true) ||
                        normalised.endsWith("instrument", ignoreCase = true) -> music.add(index)
                }
            }

            return YamnetLabels(
                displayNameById = names,
                speechIndices = speech.toIntArray(),
                musicIndices = music.toIntArray(),
            )
        }
    }
}
