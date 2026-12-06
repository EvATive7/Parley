package io.github.evative7.parley.asr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptDivergenceTest {
    @Test fun `punctuation and CJK spacing are equivalent`() {
        assertFalse(TranscriptDivergence.isSubstantive("明天下午开会", "明天下午开会。"))
        assertFalse(TranscriptDivergence.isSubstantive("明天下午开会", "明天 下午 开会"))
    }

    @Test fun `one character content replacement is substantive`() {
        assertTrue(TranscriptDivergence.isSubstantive("我买了一只猫", "我买了一支笔"))
    }

    @Test fun `numbers and negation are substantive`() {
        assertTrue(TranscriptDivergence.isSubstantive("转15元", "转50元"))
        assertTrue(TranscriptDivergence.isSubstantive("我去", "我不去"))
        assertTrue(TranscriptDivergence.isSubstantive("I will go", "I will not go"))
    }

    @Test fun `question and imperative particles are substantive`() {
        assertTrue(TranscriptDivergence.isSubstantive("手机呢", "手机"))
        assertTrue(TranscriptDivergence.isSubstantive("走吧", "走"))
    }

    @Test fun `sentence edge particles alone are not substantive`() {
        assertFalse(TranscriptDivergence.isSubstantive("明天见", "明天见啊"))
    }
}
