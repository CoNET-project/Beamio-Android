package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendHoldBookTest {
    private val book = SendHoldBook(45_000L)

    @Test fun answerWithItsMarkEndsOnlyThatInstance() {
        val old = book.begin(7, 0); val new = book.begin(7, 10)
        assertEquals(old, book.answer(7, old))
        assertEquals(1, book.size()); assertEquals(new, book.answer(7, new)); assertTrue(book.isEmpty())
    }

    @Test fun lateAnswerOfAnEndedInstanceDoesNotEndTheNewOneWithTheSameNumber() {
        val old = book.begin(7, 0); assertEquals(old, book.answer(7, old))
        val new = book.begin(7, 10)
        assertNull(book.answer(7, old)); assertEquals(1, book.size())
        assertEquals(new, book.answer(7, new))
    }

    @Test fun timeoutOfAnEndedInstanceDoesNotEndTheNewOneWithTheSameNumber() {
        val old = book.begin(7, 0); book.answer(7, old)
        val new = book.begin(7, 10)
        assertFalse(book.timeout(old)); assertEquals(1, book.size())
        assertTrue(book.timeout(new)); assertTrue(book.isEmpty())
    }

    @Test fun answerWithoutAMarkEndsAnInstanceOnlyWhenItIsTheOnlyOneOfThatNumber() {
        val a = book.begin(7, 0)
        assertEquals(a, book.answer(7, null))
        book.begin(8, 0); book.begin(8, 1)
        assertNull(book.answer(8, null)); assertEquals(2, book.size())
        assertNull(book.answer(9, null))
    }

    @Test fun answerWithAnUnknownMarkEndsNothing() {
        book.begin(7, 0); assertNull(book.answer(7, 999L)); assertEquals(1, book.size())
    }

    @Test fun pruneDropsOnlyInstancesOlderThanTheLimit() {
        book.begin(1, 0); book.begin(2, 40_000)
        assertEquals(1, book.prune(50_000)); assertEquals(1, book.size())
    }

    @Test fun aMarkOfAnotherRequestNumberEndsNothing() {
        val a = book.begin(7, 0)
        assertNull(book.answer(8, a)); assertEquals(1, book.size())
        assertEquals(a, book.answer(7, a))
    }
}
