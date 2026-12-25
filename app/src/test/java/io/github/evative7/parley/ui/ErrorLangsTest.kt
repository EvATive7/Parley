package io.github.evative7.parley.ui

import io.github.evative7.parley.model.Lang
import io.github.evative7.parley.state.CardStage
import io.github.evative7.parley.state.CardState
import io.github.evative7.parley.state.LangPair
import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorLangsTest {
    private val zh = Lang("zh-CN")
    private val ja = Lang("ja")

    @Test
    fun usesCardLanguagePairInOrderWhenThereIsNoReader() {
        val card = card(LangPair(zh, ja))

        assertEquals(listOf(zh, ja), errorLangs(card, null))
    }

    @Test
    fun usesOnlyReaderLanguageWhenProvided() {
        val card = card(LangPair(zh, ja))

        assertEquals(listOf(ja), errorLangs(card, ja))
    }

    @Test
    fun removesDuplicateCardLanguages() {
        val card = card(LangPair(zh, zh))

        assertEquals(listOf(zh), errorLangs(card, null))
    }

    private fun card(langs: LangPair) = CardState(
        id = 1L,
        langs = langs,
        stage = CardStage.Error,
    )
}
