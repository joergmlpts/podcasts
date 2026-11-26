package org.joergmlpts.podcasts.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YamnetLabelsTest {

    private val labelJson = """
        {
          "0": "Speech",
          "1": "Child speech",
          "2": "Conversation",
          "3": "Music",
          "4": "Pop music",
          "5": "Musical instrument",
          "6": "Trumpet",
          "7": "Singing",
          "8": "Brass instrument",
          "9": "Music of Latin America",
          "10": "Dog barking"
        }
    """

    private val labels = YamnetLabels.parse(labelJson)

    @Test
    fun classCountMatchesTheNumberOfEntries() {
        assertEquals(11, labels.classCount)
    }

    @Test
    fun speechLabelsAreResolvedByDisplayName() {
        assertEquals(listOf(0, 1, 2), labels.speechIndices.toList())
    }

    @Test
    fun musicLabelsIncludeGenresInstrumentsAndVocalMusic() {
        val music = labels.musicIndices.toList()
        assertTrue(music.containsAll(listOf(3, 4, 5, 7, 8, 9)))
        assertEquals(listOf(3, 4, 5, 7, 8, 9), music)
    }

    @Test
    fun unrelatedLabelsBelongToNeitherSet() {
        assertTrue(labels.speechIndices.toList().doesNotContain(6))
        assertTrue(labels.musicIndices.toList().doesNotContain(6))
        assertTrue(labels.speechIndices.toList().doesNotContain(10))
        assertTrue(labels.musicIndices.toList().doesNotContain(10))
    }

    @Test
    fun displayNameLooksUpByIndex() {
        assertEquals("Speech", labels.displayName(0))
        assertEquals("Music of Latin America", labels.displayName(9))
    }

    @Test
    fun displayNameForAnUnknownIndex_isEmpty() {
        assertEquals("", labels.displayName(999))
    }

    @Test
    fun emptySetsAreAllowedWhenNoLabelsMatch() {
        val onlyNoise = YamnetLabels.parse("""{"0": "Wind noise", "1": "Rain"}""")

        assertTrue(onlyNoise.speechIndices.isEmpty())
        assertTrue(onlyNoise.musicIndices.isEmpty())
        assertEquals(2, onlyNoise.classCount)
    }

    private fun List<Int>.doesNotContain(value: Int) = !contains(value)
}
