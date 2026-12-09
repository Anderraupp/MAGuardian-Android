package com.maguardian.security.ui

import android.app.AlertDialog
import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup)
            (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else emptyList()

    private fun openBlockedDialog(activity: MainActivity): AlertDialog {
        activity.findViewById<View>(R.id.btnReportNumber).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        ShadowAlertDialog.getLatestAlertDialog()
            .getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return ShadowAlertDialog.getLatestAlertDialog()
    }

    private fun rowViews(dialog: AlertDialog): List<TextView> {
        val scroll = descendants(shadowOf(dialog).view).filterIsInstance<ScrollView>().single()
        val rowsContainer = scroll.getChildAt(0) as LinearLayout
        return (0 until rowsContainer.childCount)
            .map { rowsContainer.getChildAt(it) }
            .filterIsInstance<TextView>()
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

    @Test fun searchesBlockedNumbersByPartialFormattedAndMissingQueriesAndUnblocksSelected() {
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
            assertEquals(
                "Bloqueados (2)",
                reportDialog.getButton(DialogInterface.BUTTON_NEUTRAL).text.toString()
            )
            reportDialog.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val listDialog = ShadowAlertDialog.getLatestAlertDialog()
            val customView = shadowOf(listDialog).view
            val views = descendants(customView)
            val searchInput = views.filterIsInstance<EditText>().single()
            val statusView = views.filterIsInstance<TextView>()
                .first { it !is EditText && it.text.toString().contains("desbloquear") }

            // Initial list shows both sorted numbers as clickable rows inside ScrollView
            assertEquals(listOf("4141022517", "45999123456"), rowViews(listDialog).map { it.text.toString() })

            // Search by partial digits
            searchInput.setText("3456")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("45999123456"), rowViews(listDialog).map { it.text.toString() })
            assertTrue(statusView.text.toString().contains("1 número(s) encontrado(s)"))

            // Search with +55 and punctuation finds exact blocked number
            searchInput.setText("+55 (41) 4102-2517")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("4141022517"), rowViews(listDialog).map { it.text.toString() })
            assertEquals(
                "Número bloqueado — toque abaixo para desbloquear",
                statusView.text.toString()
            )

            // Search non-blocked number shows not found
            searchInput.setText("11988887777")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(rowViews(listDialog).isEmpty())
            assertEquals(
                "Número não encontrado na lista de bloqueados.",
                statusView.text.toString()
            )

            // Filter again and tap to cancel, then confirm unblock
            searchInput.setText("2517")
            shadowOf(Looper.getMainLooper()).idle()
            rowViews(listDialog).single().performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val cancelDialog = ShadowAlertDialog.getLatestAlertDialog()
            assertEquals("Desbloquear número", shadowOf(cancelDialog).title.toString())
            cancelDialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(PrefsHelper.isNumberBlocked(ctx, "+554141022517"))

            val reopen = openBlockedDialog(activity)
            descendants(shadowOf(reopen).view).filterIsInstance<EditText>().single().setText("2517")
            shadowOf(Looper.getMainLooper()).idle()
            rowViews(reopen).single().performClick()
            shadowOf(Looper.getMainLooper()).idle()

            ShadowAlertDialog.getLatestAlertDialog()
                .getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(PrefsHelper.isNumberBlocked(ctx, "+554141022517"))
            assertTrue(PrefsHelper.isNumberBlocked(ctx, "+5545999123456"))
            assertEquals(setOf("45999123456"), PrefsHelper.getBlockedNumbers(ctx))
            assertEquals("✅ Número 4141022517 desbloqueado", ShadowToast.getTextOfLatestToast())
        } finally {
            controller.stop().destroy()
        }
    }

    @Test fun findsAndUnblocksNumberPresentInCommunityCache() {
        val ctx = RuntimeEnvironment.getApplication()
        PrefsHelper.saveCommunityBlocks(ctx, setOf("41999887766"))
        assertTrue(PrefsHelper.isNumberBlocked(ctx, "+5541999887766"))

        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        try {
            val activity = controller.get()
            GuardianNavigation.selectMain(activity, true)
            val dialog = openBlockedDialog(activity)
            descendants(shadowOf(dialog).view).filterIsInstance<EditText>().single().setText("887766")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("41999887766"), rowViews(dialog).map { it.text.toString() })

            rowViews(dialog).single().performClick()
            shadowOf(Looper.getMainLooper()).idle()
            ShadowAlertDialog.getLatestAlertDialog()
                .getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(PrefsHelper.isNumberBlocked(ctx, "+5541999887766"))
        } finally {
            controller.stop().destroy()
        }
    }
}
