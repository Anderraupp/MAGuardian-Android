package com.maguardian.security.util

import java.util.Locale

/** Identificação por nome ou número confirmado/relatado de operadora; não é evidência de fraude. */
object CarrierCallPolicy {
    // Correspondência exata: não estender denúncias a faixas ou números vizinhos.
    // O nome comercial visto no discador pode não chegar ao CallScreeningService.
    private val reportedCarrierNumbers = mapOf(
        // TIM — números relatados/confirmados e códigos oficiais
        "1142145253" to "TIM",
        "1131620000" to "TIM",
        "1131620001" to "TIM",
        "1056" to "TIM",
        "144" to "TIM",
        // Vivo — números confirmados de televendas/cobrança e códigos oficiais
        "1131511000" to "VIVO",
        "1131511001" to "VIVO",
        "1131511002" to "VIVO",
        "1156465054" to "VIVO",
        "1158556002" to "VIVO",
        "1156423100" to "VIVO",
        "1158555554" to "VIVO",
        "1158556119" to "VIVO",
        "1158556460" to "VIVO",
        "1156459293" to "VIVO",
        "1158555124" to "VIVO",
        "1158555524" to "VIVO",
        "8009153003" to "VIVO",
        "3030151515" to "VIVO",
        "1058" to "VIVO",
        "10615" to "VIVO",
        "8486" to "VIVO",
        // Claro — números confirmados de televendas/cobrança e códigos oficiais
        "1131121000" to "CLARO",
        "1131121001" to "CLARO",
        "1140054545" to "CLARO",
        "1140054546" to "CLARO",
        "1140054547" to "CLARO",
        "1140022000" to "CLARO",
        "1140022001" to "CLARO",
        "1140022002" to "CLARO",
        "8006998003" to "CLARO",
        "3037201234" to "CLARO",
        "1052" to "CLARO",
        "10621" to "CLARO"
    )

    private val carrierName = Regex(
        """(?<![\p{L}\p{N}_])(?:TIM|VIVO|CLARO)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    fun identifiedCarrier(displayName: String, number: String = ""): String? =
        reportedCarrierNumbers[PrefsHelper.normalizeForBlock(number)]
            ?: carrierName.find(displayName)?.value?.uppercase(Locale.ROOT)
}
