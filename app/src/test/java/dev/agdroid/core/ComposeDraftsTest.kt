package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComposeDraftsTest {
    // отправленный черновик ушёл: иначе следующее «Отправить» вставило бы его в терминал второй раз
    @Test fun aSentOrEmptiedDraftIsGone() {
        val d = ComposeDrafts()
        d.keep("A", "S", "git push")
        d.keep("A", "S", "")
        assertNull(d.text("A"))
        d.keep("A", "S", "git push")
        d.drop("A")
        assertNull(d.text("A"))
    }

    // остановленная половина остаётся в списке и вернётся — её черновик не «потерян»; ушедшая из списка — потерян,
    // но только пока показанная половина ещё есть, иначе закончилась вся сессия и вопрос задаёт её карточка
    @Test fun onlyADraftOfASideGoneFromTheSplitIsStranded() {
        val d = ComposeDrafts()
        d.keep("B", "S", "ответ для правой")
        d.keep("X", "other", "чужая сессия")
        assertNull(d.stranded("S", shown = "A", listed = listOf("A", "B")))
        assertEquals("B", d.stranded("S", shown = "A", listed = listOf("A")))
        assertNull(d.stranded("S", shown = "A", listed = listOf("B")))
    }

    @Test fun dropIfRevisionDropsOnlyMatchingRevisionAndPreservesNewerEdits() {
        val d = ComposeDrafts()
        val rev1 = d.keep("P", "S", "draft A")
        val rev2 = d.keep("P", "S", "draft B")
        org.junit.Assert.assertTrue(rev2 > rev1)
        // Stale completion from rev1 must NOT erase newer draft B
        org.junit.Assert.assertFalse(d.dropIfRevision("P", rev1))
        assertEquals("draft B", d.text("P"))
        assertEquals(rev2, d.revision("P"))
        // Even re-typing the same text advances revision so rev1 still cannot drop it
        val rev3 = d.keep("P", "S", "draft A")
        org.junit.Assert.assertTrue(rev3 > rev2)
        org.junit.Assert.assertFalse(d.dropIfRevision("P", rev1))
        assertEquals("draft A", d.text("P"))
        // Matching current revision drops cleanly
        org.junit.Assert.assertTrue(d.dropIfRevision("P", rev3))
        assertNull(d.text("P"))
        assertEquals(0L, d.revision("P"))
    }

    @Test fun claimBlocksDuplicateDeliveryPreservesRevisionOnUnchangedTextAndClearsOnEdit() {
        val d = ComposeDrafts()
        val rev1 = d.keep("P", "S", "draft A")
        val claim1 = d.claim("P", rev1)
        org.junit.Assert.assertNotNull(claim1)
        // Second claim on same revision fails (prevents duplicate submit across recreation).
        assertNull(d.claim("P", rev1))
        // Unchanged text (e.g. caret/selection move) preserves revision and active claim.
        assertEquals(rev1, d.keep("P", "S", "draft A"))
        val snap = d.draft("P")!!
        assertEquals("draft A", snap.text)
        assertEquals(rev1, snap.revision)
        assertEquals(claim1, snap.claimId)
        org.junit.Assert.assertTrue(snap.claiming)

        // Discarded delivery releases claim1 so retry acquires a distinct claim2 on the SAME revision.
        org.junit.Assert.assertTrue(d.settleClaim("P", rev1, claim1!!, ComposeDrafts.ClaimOutcome.DISCARDED))
        org.junit.Assert.assertFalse(d.draft("P")!!.claiming)
        val claim2 = d.claim("P", rev1)
        org.junit.Assert.assertNotNull(claim2)
        org.junit.Assert.assertTrue(claim2!! > claim1)

        // Stale callback from claim1 CANNOT unlock retry claim2 on the same revision!
        org.junit.Assert.assertFalse(d.settleClaim("P", rev1, claim1, ComposeDrafts.ClaimOutcome.DISCARDED))
        assertEquals(claim2, d.draft("P")!!.claimId)
        assertNull(d.claim("P", rev1))

        // Uncertain I/O failure keeps draft with uncertain=true and releases claim without auto-retry.
        org.junit.Assert.assertTrue(d.settleClaim("P", rev1, claim2, ComposeDrafts.ClaimOutcome.UNCERTAIN))
        val afterUncertain = d.draft("P")!!
        assertEquals("draft A", afterUncertain.text)
        org.junit.Assert.assertTrue(afterUncertain.uncertain)
        org.junit.Assert.assertFalse(afterUncertain.claiming)

        // A subsequent discarded retry on the same revision MUST preserve the prior uncertain warning!
        val claim3 = d.claim("P", rev1)!!
        org.junit.Assert.assertTrue(d.draft("P")!!.uncertain)
        org.junit.Assert.assertTrue(d.settleClaim("P", rev1, claim3, ComposeDrafts.ClaimOutcome.DISCARDED))
        org.junit.Assert.assertTrue(d.draft("P")!!.uncertain)
        org.junit.Assert.assertFalse(d.draft("P")!!.claiming)

        // Editing to B advances revision and clears claim & uncertain flag while leaving rev1 unmatchable.
        val rev2 = d.keep("P", "S", "draft B")
        org.junit.Assert.assertTrue(rev2 > rev1)
        org.junit.Assert.assertFalse(d.draft("P")!!.claiming)
        org.junit.Assert.assertFalse(d.draft("P")!!.uncertain)
        org.junit.Assert.assertFalse(d.dropIfRevision("P", rev1))
        assertEquals("draft B", d.text("P"))
    }
}
