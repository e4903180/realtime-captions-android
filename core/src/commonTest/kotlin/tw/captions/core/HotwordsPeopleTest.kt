package tw.captions.core

import kotlin.test.Test
import kotlin.test.assertEquals

class HotwordsPeopleTest {
    @Test
    fun addsChineseNamesAfterVocabulary() {
        assertEquals(
            listOf("頭份", "林怡君", "小美"),
            Hotwords.withPeople(listOf("頭份", "林怡君"), listOf("小美", " 林怡君 ", "A", "Amy", "爸")),
        )
    }

    @Test
    fun keepsTheLimit() {
        val many = List(Hotwords.MAX_WORDS) { "詞$it" }
        assertEquals(many, Hotwords.withPeople(many, listOf("小美")))
    }
}
