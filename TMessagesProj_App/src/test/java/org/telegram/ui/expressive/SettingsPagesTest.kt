package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.CacheByChatsController
import org.telegram.tgnet.TLRPC

/** What the pages of the settings and the login decide without a screen. */
class SettingsPagesTest {

    @Test
    fun notifications_sayTheFirstThingToPutRight() {
        assertEquals(NotifyTrouble.NotAllowed, notifyTrouble(allowed = false, restricted = true, push = false, keptAlive = false))
        assertEquals(NotifyTrouble.Restricted, notifyTrouble(allowed = true, restricted = true, push = true, keptAlive = true))
        assertEquals(NotifyTrouble.NoPush, notifyTrouble(allowed = true, restricted = false, push = false, keptAlive = false))
        // Without a push service there is still news while the app keeps itself running.
        assertNull(notifyTrouble(allowed = true, restricted = false, push = false, keptAlive = true))
        assertNull(notifyTrouble(allowed = true, restricted = false, push = true, keptAlive = false))
    }

    @Test
    fun notifications_comeBackAsTheyWere() {
        assertEquals(listOf(NotifyKind.Groups, NotifyKind.Reactions), notifyKindsToRestore(setOf("Reactions", "Groups", "SomethingElse")))
        assertEquals(NotifyKind.entries, notifyKindsToRestore(null))
        assertEquals(NotifyKind.entries, notifyKindsToRestore(emptySet()))
    }

    @Test
    fun files_goAtOnceOnlyWhenLessIsKept() {
        val day = CacheByChatsController.KEEP_MEDIA_ONE_DAY
        val week = CacheByChatsController.KEEP_MEDIA_ONE_WEEK
        val forever = CacheByChatsController.KEEP_MEDIA_FOREVER
        assertTrue(keepsLess(forever, week))
        assertTrue(keepsLess(week, day))
        assertFalse(keepsLess(day, week))
        assertFalse(keepsLess(week, forever))
        assertFalse(keepsLess(week, week))
    }

    @Test
    fun languages_mostLookedForComeFirst() {
        val codes = listOf("de", "en", "zh_hant", "ar", "zh_hans")
        assertEquals(listOf("zh_hans", "zh_hant", "en", "de", "ar"), languagesInOrder(codes) { it })
        // Until a language is picked, a Chinese system shows Chinese although the setting still says English.
        assertEquals("zh_hans", shownLanguage(bundledChinese = true, current = "en"))
        assertEquals("en", shownLanguage(bundledChinese = false, current = "en"))
    }

    @Test
    fun twoStep_saysWhatIsMissing() {
        val nothing = TwoStepInput()
        assertNotNull(twoStepProblem(TwoStepDialogMode.ConfirmEmail, nothing))
        assertNull(twoStepProblem(TwoStepDialogMode.ConfirmEmail, TwoStepInput(code = "123456")))
        assertNotNull(twoStepProblem(TwoStepDialogMode.Disable, nothing))
        assertNull(twoStepProblem(TwoStepDialogMode.Disable, TwoStepInput(old = "now")))
        assertNotNull(twoStepProblem(TwoStepDialogMode.Change, TwoStepInput(new = "next", again = "next")))
        assertNotNull(twoStepProblem(TwoStepDialogMode.Change, TwoStepInput(old = "now", new = "next", again = "other")))
        assertNull(twoStepProblem(TwoStepDialogMode.Change, TwoStepInput(old = "now", new = "next", again = "next")))
        assertNull(twoStepProblem(TwoStepDialogMode.Enable, TwoStepInput(new = "next", again = "next")))
        assertNotNull(twoStepProblem(TwoStepDialogMode.Email, TwoStepInput(old = "now", email = "nobody")))
        assertNull(twoStepProblem(TwoStepDialogMode.Email, TwoStepInput(old = "now", email = "somebody@example.com")))
    }

    @Test
    fun phoneNumber_typedOrPasted() {
        assertEquals("86 138 0013 8000", phoneTyped("86 138 0013 8000"))
        // Pasted after the code of the country that stands there already.
        assertEquals("8613800138000", phoneTyped("86 +8613800138000"))
        assertEquals("86 138 00138000", phoneTyped("+86 (138) 0013-8000"))
        assertEquals("86 13800138000", phoneTyped("0086 13800138000"))
        assertEquals("", phoneTyped(" "))
        assertEquals(20, phoneTyped("1".repeat(40)).length)
    }

    @Test
    fun loginCode_isTypedAnewOnlyWhenTheServerRefusesIt() {
        for (refused in listOf("PHONE_CODE_INVALID", "PHONE_CODE_EXPIRED", "PHONE_CODE_EMPTY", "CODE_INVALID", "EMAIL_VERIFY_EXPIRED")) {
            assertTrue(refused, codeRefused(ExpressiveRpcException(400, refused)))
        }
        for (other in listOf("", "TIMEOUT", "FLOOD_WAIT_30", "SESSION_PASSWORD_NEEDED", "PHONE_NUMBER_INVALID")) {
            assertFalse(other, codeRefused(ExpressiveRpcException(-1, other)))
        }
        assertFalse(codeRefused(java.io.IOException("no route to host")))
    }

    @Test
    fun codeLength_onlyWhereTheServerSaysIt() {
        assertEquals(5, statedCodeLength(TLRPC.TL_auth_sentCodeTypeApp().apply { length = 5 }))
        assertEquals(3, statedCodeLength(TLRPC.TL_auth_sentCodeTypeMissedCall().apply { length = 3 }))
        // The field shows five digits for these, but nobody said so: the code is not sent before it is confirmed.
        assertEquals(0, statedCodeLength(TLRPC.TL_auth_sentCodeTypeFlashCall()))
        assertEquals(0, statedCodeLength(TLRPC.TL_auth_sentCodeTypeSmsWord()))
        assertEquals(0, statedCodeLength(null))
    }
}
