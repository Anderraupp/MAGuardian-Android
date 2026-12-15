package com.maguardian.security.service

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.Connection
import com.maguardian.security.util.CallOverlayManager
import com.maguardian.security.util.PrefsHelper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import java.util.concurrent.TimeUnit

@Implements(Call.Details::class)
class VerifiedCallDetailsShadow {
    var number: String = "+5545999123456"
    var displayName: String = ""
    var verification: Int = Connection.VERIFICATION_STATUS_NOT_VERIFIED

    @Implementation fun getHandle(): Uri = Uri.fromParts("tel", number, null)
    @Implementation fun getCallerDisplayName(): String = displayName
    @Implementation fun getCallDirection(): Int = Call.Details.DIRECTION_INCOMING
    @Implementation(minSdk = 30) fun getCallerNumberVerificationStatus(): Int = verification
}

/** Reforço do bloqueio (1.6.54): Origem Verificada, razão social das operadoras e 0303 sem o zero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class,
    shadows = [VerifiedCallDetailsShadow::class, CarrierScreeningServiceShadow::class])
class CallBlockingReinforcementTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun prepare() {
        CallOverlayManager.dismiss(context)
        shadowOf(Looper.getMainLooper()).idle()
        ShadowSettings.setCanDrawOverlays(true)
        context.getSharedPreferences("maguardian_prefs", 0).edit().clear().commit()
        PrefsHelper.setSubscriptionActive(context, true)
        PrefsHelper.setBlockTelemarketingEnabled(context, true)
        PrefsHelper.setCallAlertsEnabled(context, false)
    }

    @After fun cleanUp() {
        CallOverlayManager.dismiss(context)
        shadowOf(Looper.getMainLooper()).idle()
        ShadowSettings.setCanDrawOverlays(false)
    }

    private fun screen(
        number: String,
        name: String = "",
        verification: Int = Connection.VERIFICATION_STATUS_NOT_VERIFIED
    ): CallScreeningService.CallResponse {
        val details = Shadow.newInstanceOf(Call.Details::class.java)
        Shadow.extract<VerifiedCallDetailsShadow>(details).apply {
            this.number = number
            displayName = name
            this.verification = verification
        }
        val controller = Robolectric.buildService(CallScannerService::class.java).create()
        try {
            controller.get().onScreenCall(details)
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            return requireNotNull(
                Shadow.extract<CarrierScreeningServiceShadow>(controller.get()).response
            )
        } finally {
            controller.destroy()
        }
    }

    @Test fun spoofedNumberIsBlockedWithTheExistingSwitch() {
        val response = screen("+5545999123456", verification = Connection.VERIFICATION_STATUS_FAILED)
        assertTrue(response.disallowCall)
        assertTrue(response.silenceCall)
        assertFalse("Preservar histórico de chamadas", response.skipCallLog)
    }

    @Test fun spoofedNumberOnlyAlertsWhenTheSwitchIsOff() {
        PrefsHelper.setBlockTelemarketingEnabled(context, false)
        assertFalse(screen("+5545999123456", verification = Connection.VERIFICATION_STATUS_FAILED).disallowCall)
    }

    @Test fun spoofedNumberKeepsSubscriptionRule() {
        PrefsHelper.setSubscriptionActive(context, false)
        assertFalse(screen("+5545999123456", verification = Connection.VERIFICATION_STATUS_FAILED).disallowCall)
    }

    @Test fun explicitlyAllowedNumberIsNeverBlockedEvenIfVerificationFails() {
        PrefsHelper.allowNumber(context, "+5545999123456")
        assertFalse(screen("+5545999123456", verification = Connection.VERIFICATION_STATUS_FAILED).disallowCall)
    }

    @Test fun hiddenNumberIsNotBlockedByVerificationStatus() {
        assertFalse(screen("", verification = Connection.VERIFICATION_STATUS_FAILED).disallowCall)
    }

    @Test fun verifiedAndUnverifiedPersonalNumbersStillRing() {
        for (status in listOf(Connection.VERIFICATION_STATUS_PASSED, Connection.VERIFICATION_STATUS_NOT_VERIFIED)) {
            for (number in listOf("+5545999123456", "045988123456", "+5511987654321", "08007290001")) {
                assertFalse("$number/$status", screen(number, verification = status).disallowCall)
            }
        }
    }

    @Test fun carrierLegalNamesShownByVerifiedCallsAreBlocked() {
        for (name in listOf("TELEFONICA BRASIL S.A.", "Telefônica", "OI S.A.", "Oi Fibra", "NEXTEL")) {
            assertTrue(name, screen("+551133334444", name, Connection.VERIFICATION_STATUS_PASSED).disallowCall)
        }
        PrefsHelper.setBlockTelemarketingEnabled(context, false)
        for (name in listOf("TELEFONICA BRASIL S.A.", "OI S.A.")) {
            assertFalse(name, screen("+551133334444", name, Connection.VERIFICATION_STATUS_PASSED).disallowCall)
        }
    }

    @Test fun carrierShortCodesWithCountryCodeAreBlocked() {
        for (number in listOf("+551056", "+551058", "+551052", "01056")) {
            assertTrue(number, screen(number).disallowCall)
        }
    }

    @Test fun telemarketing0303WithoutLeadingZeroIsBlockedOnlyWithTheSwitch() {
        for (number in listOf("3031234567", "+553031234567", "03031234567")) {
            assertTrue(number, screen(number).disallowCall)
        }
        PrefsHelper.setBlockTelemarketingEnabled(context, false)
        assertFalse(screen("3031234567").disallowCall)
    }
}
