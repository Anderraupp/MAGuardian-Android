package com.maguardian.security.ui

import android.app.AlertDialog
import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import com.maguardian.security.R
import com.maguardian.security.util.PrefsHelper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = Application::class)
class UnblockNumberDialogTest {

    @Before fun prepare() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("maguardian_prefs", 0).edit().clear().commit()
        PrefsHelper.setSubscriptionActive(ctx, true)
    }

    @Test fun showsEmptyMessageWhenNoNumberIsBlocked() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        try {
            val activity = controller.get()
            GuardianNavigation.selectMain(activity, true)
            activity.findViewById<View>(R.id.btnReportNumber).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val reportDialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(reportDialog)
            val neutral = reportDialog.getButton(DialogInterface.BUTTON_NEUTRAL)
            assertEquals("Bloqueados", neutral.text.toString())

            neutral.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val emptyDialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotSame(reportDialog, emptyDialog)
            val shadowEmpty = shadowOf(emptyDialog)
            assertEquals("Números bloqueados", shadowEmpty.title.toString())
            assertEquals(
                "Nenhum número bloqueado manualmente no momento.",
                shadowEmpty.message.toString()
            )
        } finally {
            controller.stop().destroy()
        }
    }

    @Test fun listsBlockedNumbersAndUnblocksOnlySelectedAfterConfirmation() {
        val ctx = RuntimeEnvironment.getApplication()
        PrefsHelper.blockNumber(ctx, "+5545999123456")
        PrefsHelper.blockNumber(ctx, "04141022517")

        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        try {
            val activity = controller.get()
            GuardianNavigation.selectMain(activity, true)
            activity.findViewById<View>(R.id.btnReportNumber).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val reportDialog = ShadowAlertDialog.getLatestAlertDialog()
            val neutral = reportDialog.getButton(DialogInterface.BUTTON_NEUTRAL)
            assertEquals("Bloqueados (2)", neutral.text.toString())

            neutral.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val listDialog = ShadowAlertDialog.getLatestAlertDialog()
            val shadowList = shadowOf(listDialog)
            assertEquals("Toque para desbloquear", shadowList.title.toString())
            assertEquals(listOf("4141022517", "45999123456"), shadowList.items.map { it.toString() })

            // Tap first item -> cancel keeps it blocked
            shadowList.clickOnItem(0)
            shadowOf(Looper.getMainLooper()).idle()
            val cancelDialog = ShadowAlertDialog.getLatestAlertDialog()
            assertEquals("Desbloquear número", shadowOf(cancelDialog).title.toString())
            cancelDialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(PrefsHelper.isNumberBlocked(ctx, "+554141022517"))
            assertTrue(PrefsHelper.isNumberBlocked(ctx, "+5545999123456"))

            // Open again -> confirm unblocks only the chosen number
            activity.findViewById<View>(R.id.btnReportNumber).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            ShadowAlertDialog.getLatestAlertDialog()
                .getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0)
            shadowOf(Looper.getMainLooper()).idle()

            val confirmDialog: AlertDialog = ShadowAlertDialog.getLatestAlertDialog()
            confirmDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(PrefsHelper.isNumberBlocked(ctx, "+554141022517"))
            assertTrue(PrefsHelper.isNumberBlocked(ctx, "+5545999123456"))
            assertEquals(setOf("45999123456"), PrefsHelper.getBlockedNumbers(ctx))
            assertEquals("✅ Número 4141022517 desbloqueado", ShadowToast.getTextOfLatestToast())
        } finally {
            controller.stop().destroy()
        }
    }
}
