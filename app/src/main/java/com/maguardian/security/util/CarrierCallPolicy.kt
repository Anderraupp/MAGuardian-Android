package com.maguardian.security.util

import java.text.Normalizer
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

    // Nome comercial ou razão social exibidos pela rede. Com o "Origem Verificada" da
    // ANATEL (que substituiu a obrigatoriedade do 0303 em 2025) a chamada pode chegar
    // com a razão social, ex.: "TELEFONICA BRASIL S.A." para a Vivo.
    private val carrierNames = listOf(
        "TIM" to "TIM",
        "VIVO" to "VIVO",
        "TELEFONICA" to "VIVO",
        "CLARO" to "CLARO",
        "NEXTEL" to "CLARO",
        "OI" to "OI"
    )

    private val carrierName = Regex(
        """(?<![\p{L}\p{N}_])(?:${carrierNames.joinToString("|") { it.first }})(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    fun identifiedCarrier(displayName: String, number: String = ""): String? =
        reportedCarrierNumber(number) ?: carrierFromName(displayName)

    private fun reportedCarrierNumber(number: String): String? {
        reportedCarrierNumbers[PrefsHelper.normalizeForBlock(number)]?.let { return it }
        // Códigos curtos (1056, 1058, 1052...) podem chegar com +55 ou com zero na frente.
        val digits = number.filter { it.isDigit() }
        val shortCode = when {
            digits.startsWith("55") && digits.length in 5..7 -> digits.substring(2)
            digits.startsWith("0") && digits.length in 4..6 -> digits.trimStart('0')
            else -> return null
        }
        return if (shortCode.length in 3..5) reportedCarrierNumbers[shortCode] else null
    }

    private fun carrierFromName(displayName: String): String? {
        if (displayName.isBlank()) return null
        // "Telefônica" e "TELEFONICA" devem ser tratados igual.
        val plain = Normalizer.normalize(displayName, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        val found = carrierName.find(plain)?.value?.uppercase(Locale.ROOT) ?: return null
        return carrierNames.firstOrNull { it.first == found }?.second ?: found
    }
}
