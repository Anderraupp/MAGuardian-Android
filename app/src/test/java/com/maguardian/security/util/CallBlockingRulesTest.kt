package com.maguardian.security.util

import org.junit.Assert.*
import org.junit.Test

/** Regras novas de identificação (1.6.54): sem ampliar bloqueio para números comuns. */
class CallBlockingRulesTest {
    @Test fun carrierLegalAndBrandNamesFromVerifiedCallsAreRecognized() {
        for ((label, expected) in listOf(
            "TELEFONICA BRASIL S.A." to "VIVO", "Telefônica" to "VIVO", "telefonica" to "VIVO",
            "NEXTEL" to "CLARO", "OI S.A." to "OI", "Oi Fibra" to "OI", "oi" to "OI",
            "TIM S A" to "TIM", "Vivo Empresas" to "VIVO", "Claro S.A." to "CLARO"
        )) {
            assertEquals(label, expected, CarrierCallPolicy.identifiedCarrier(label))
        }
    }

    @Test fun newCarrierNamesDoNotMatchPartsOfOtherWords() {
        for (label in listOf(
            "Oiapoque", "Boi Gordo", "Moinho", "Telefonicas Unidas", "Nextelecom",
            "Joia", "Heroi", "Timóteo", "Declaro", "VIVONET", "Cláudio"
        )) {
            assertNull(label, CarrierCallPolicy.identifiedCarrier(label))
        }
    }

    @Test fun carrierShortCodesAreRecognizedWithCountryCodeOrLeadingZero() {
        for ((number, expected) in listOf(
            "1056" to "TIM", "+551056" to "TIM", "01056" to "TIM", "+55144" to "TIM",
            "1058" to "VIVO", "+551058" to "VIVO", "+55 8486" to "VIVO",
            "1052" to "CLARO", "01052" to "CLARO", "+5510621" to "CLARO"
        )) {
            assertEquals(number, expected, CarrierCallPolicy.identifiedCarrier("", number))
        }
        for (number in listOf("10560", "+5510560", "0105", "+55190", "190", "+5545999123456")) {
            assertNull(number, CarrierCallPolicy.identifiedCarrier("", number))
        }
    }

    @Test fun anatel0303IsRecognizedEvenWithoutTheLeadingZero() {
        for (number in listOf(
            "03031234567", "0303 123 4567", "+5503031234567", "+553031234567",
            "553031234567", "3031234567"
        )) {
            assertTrue(number, TelemarketingDatabase.isAnatel0303(number))
            assertTrue(number, TelemarketingDatabase.check(number).matched)
            assertEquals(number, 65, PhoneAnalyzer.analyze(number).score)
        }
    }

    @Test fun ordinaryNumbersAreNotMistakenFor0303() {
        for (number in listOf(
            "3003123456", "30031234", "4130312345", "+554130312345", "303123456",
            "30312345678", "45999123456", "+5545999123456", "08007290001", ""
        )) {
            assertFalse(number, TelemarketingDatabase.isAnatel0303(number))
        }
    }

    @Test fun reasonTextNoLongerClaimsThe0303IsMandatory() {
        val reason = TelemarketingDatabase.check("03031234567").reason
        assertFalse(reason, reason.contains("exige"))
        assertTrue(reason, reason.contains("0303"))
    }
}
