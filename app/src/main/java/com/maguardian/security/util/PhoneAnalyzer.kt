package com.maguardian.security.util

object PhoneAnalyzer {

    data class Result(
        val score: Int,
        val label: String,
        val emoji: String,
        val reasons: List<String>
    )

    /**
     * Classifica o número apenas por critérios verificáveis (sem somatória de pontos heurísticos).
     * Números seguros fora da lista de contatos — incluindo celulares comuns, ligações com
     * código de operadora (015/021), 0800 legítimos ou internacionais — não acumulam pontos
     * artificiais e permanecem como "Ligação Segura".
     */
    fun analyze(rawNumber: String): Result {
        val raw = rawNumber.replace("[^+0-9]".toRegex(), "")

        val digits = raw.filter { it.isDigit() }
        val isAnatel0303 = digits.startsWith("0303") ||
            digits.startsWith("550303") ||
            digits.startsWith("55303") ||
            TelemarketingDatabase.isAnatel0303(raw)   // inclui "303xxxxxxx" (sem o zero)

        // ── Prefixo 0303 — código da ANATEL para telemarketing ativo ──
        if (isAnatel0303) {
            return Result(
                score = 65,
                label = "Telemarketing / Cobrança",
                emoji = "⚠️",
                reasons = listOf(
                    "Prefixo 0303 — código da ANATEL para ligações de telemarketing"
                )
            )
        }

        // ── Base local confirmada de telemarketing/spam ──
        val dbMatch = TelemarketingDatabase.check(raw)
        if (dbMatch.matched) {
            return Result(
                score = dbMatch.confidence.coerceIn(25, 100),
                label = "Telemarketing / Cobrança",
                emoji = "⚠️",
                reasons = listOf(dbMatch.reason)
            )
        }

        return Result(
            score = 0,
            label = "Ligação Segura",
            emoji = "✅",
            reasons = emptyList()
        )
    }
}
