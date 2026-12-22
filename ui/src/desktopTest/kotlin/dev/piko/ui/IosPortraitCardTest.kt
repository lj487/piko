package dev.piko.ui

import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.Person
import dev.piko.ui.viewer.personCard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosPortraitCardTest {
    @Test
    fun missingPortraitNeverShowsPosterOrVideo() {
        val person = Person("p1", "Example", videoIds = listOf("v1"))
        val covers = mapOf("v1" to "frame.jpg")
        for (posters in listOf(emptyMap(), mapOf("v1" to "A".repeat(40)))) {
            val index = PeopleIndex(listOf(person), posters = posters)
            assertEquals("", personCard(person, index, covers, portraitOnly = true).thumbnailLink)
            assertTrue(personCard(person, index, covers).thumbnailLink.isNotBlank())
        }
    }

    @Test
    fun localManualPortraitWinsOverNetwork() {
        val person = Person("p1", "Example", avatarHash = "abc", videoIds = listOf("v1"))
        val index = PeopleIndex(listOf(person), posters = mapOf("v1" to "poster"))
        val card = personCard(person, index, emptyMap(), mapOf("ABC" to "local.jpg"), portraitOnly = true)
        assertEquals("local.jpg", card.thumbnailLink)
    }
}
