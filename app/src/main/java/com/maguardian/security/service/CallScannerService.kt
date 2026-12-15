package com.maguardian.security.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.Connection
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.maguardian.security.R
import com.maguardian.security.receiver.BlockCallReceiver
import com.maguardian.security.ui.MainActivity
import com.maguardian.security.util.CallOverlayManager
import com.maguardian.security.util.CarrierCallPolicy
import com.maguardian.security.util.PhoneAnalyzer
import com.maguardian.security.util.PrefsHelper
import com.maguardian.security.util.TelemarketingDatabase

/**
 * Mantém a ROLE_CALL_SCREENING oficial no Android 10+.
 * Quando "Bloquear Telemarketing" está ativo, rejeita silenciosamente ligações
 * com score 25–69% (Telemarketing/Cobrança e Muito Suspeito).
 * Golpes confirmados (70%+) são sempre bloqueados enquanto a role estiver ativa.
 * Com o toggle ativo, também bloqueia números reprovados na verificação de origem
 * (Origem Verificada / STIR-SHAKEN, Android 11+).
 */
@RequiresApi(Build.VERSION_CODES.Q)
class CallScannerService : CallScreeningService() {

    companion object {
        const val CHANNEL_BLOCKED  = "ma_call_blocked"
        const val CHANNEL_ANALYSIS = "ma_call_analysis_v2"
        const val NOTIF_BLOCKED    = 2002
        const val NOTIF_ANALYSIS   = 2003
    }

    // Palavras-chave que identificam centrais de cobrança/telemarketing pelo sistema
    private val spamKeywords = listOf(
        "cobran", "cobrança", "cobranca", "telemar", "speech", "crédito", "credito",
        "financ", "recupera", "cartão", "cartao", "vendas", "central de", "central_de",
        "atendimento", "promotor", "collector", "collect", "spam", "golpe",
        "fraude", "banco", "empréstimo", "emprestimo", "seguro", "oferta",
        "sac ", "sac-", "call center", "callcenter", "cobrança ativa",
        // Rótulos do Samsung SmartCall / sistema operacional
        "bloqueado", "informado", "suspeito", "spam call", "possível spam",
        "possivelmente", "desconhecido", "scam", "nuisance", "robocall"
    )

    override fun onScreenCall(callDetails: Call.Details) {
        // O Android também entrega chamadas efetuadas para identificação.
        // respondToCall só bloqueia chamadas recebidas: não analisar nem emitir
        // alertas de bloqueio para chamadas efetuadas (discador ou apps de chamadas).
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) {
            return
        }

        val displayNameEarly = callDetails.callerDisplayName ?: ""
        if (displayNameEarly.isNotBlank()) {
            // Samsung/CNAM já preencheu callerDisplayName — triagem imediata
            performScreening(callDetails, displayNameEarly)
        } else {
            // callerDisplayName vazio: aguarda 500ms para Samsung SmartCall / CNAM
            // completar a consulta assíncrona antes de decidir bloqueio.
            // Mantém-se seguro abaixo do timeout do CallScreeningService (~5s).
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                performScreening(callDetails, callDetails.callerDisplayName ?: "")
            }, 500L)
        }
    }

    private fun performScreening(callDetails: Call.Details, displayName: String) {
        val number = callDetails.handle?.schemeSpecificPart ?: ""
        var result = PhoneAnalyzer.analyze(number)

        // ── Base local confirmada de telemarketing/spam (número ou nome da empresa) ──
        // Sem somatória de pontos: decide apenas por correspondência verificável.
        val dbMatch = TelemarketingDatabase.check(number, displayName)
        if (dbMatch.matched && result.reasons.none { it == dbMatch.reason }) {
            result = result.copy(
                score   = dbMatch.confidence.coerceIn(25, 100),
                label   = "Telemarketing / Cobrança",
                emoji   = "⚠️",
                reasons = result.reasons + dbMatch.reason
            )
        }

        // ── callerDisplayName: label do sistema (Samsung SmartCall / CNAM / ANATEL) ──
        val isSystemLabeledSpam = displayName.isNotBlank() &&
            spamKeywords.any { displayName.contains(it, ignoreCase = true) }

        if (isSystemLabeledSpam) {
            result = result.copy(
                score   = result.score.coerceAtLeast(25),
                label   = if (result.score < 25) "Telemarketing / Cobrança" else result.label,
                emoji   = if (result.score < 25) "⚠️" else result.emoji,
                reasons = result.reasons +
                    "Identificado como \"$displayName\" pelo sistema — central de cobrança/telemarketing"
            )
        }

        val isSubscribed        = PrefsHelper.hasFullAccess(this)
        val isExplicitlyAllowed = PrefsHelper.isNumberAllowed(this, number)
        val blockTelemarketing  = isSubscribed && PrefsHelper.isBlockTelemarketingEnabled(this)
        val isManuallyBlocked   = isSubscribed && PrefsHelper.isNumberBlocked(this, number)
        val carrier = CarrierCallPolicy.identifiedCarrier(displayName, number)
        val blockIdentifiedCarrier = blockTelemarketing && carrier != null

        // Preferência expressa do usuário, não uma indicação de golpe. Não somar
        // risco: com o toggle desligado o nome da operadora não deve bloquear.
        if (blockIdentifiedCarrier) {
            result = result.copy(
                label = if (result.score < 25) "Operadora identificada" else result.label,
                emoji = if (result.score < 25) "📞" else result.emoji,
                reasons = result.reasons + "Bloqueio de operadoras ativado — operadora identificada: $carrier"
            )
        }

        // Verifica prefixo 0303 em qualquer formato (+550303..., +55303..., 0303..., 303...)
        val digitsOnly = number.filter { it.isDigit() }
        val isAnatelTelemarketing = digitsOnly.startsWith("0303") ||
            digitsOnly.startsWith("550303") ||
            digitsOnly.startsWith("55303") ||
            TelemarketingDatabase.isAnatel0303(number)
        val isConfirmedTelemarketing = dbMatch.matched
        val isConfirmedExactSpam = dbMatch.matched && dbMatch.confidence >= 80 && !isAnatelTelemarketing

        // ── Origem Verificada (STIR/SHAKEN, Android 11+) ──
        // FAILED = a rede verificou a assinatura da chamada e ela NÃO confere: o número
        // exibido provavelmente foi falsificado. Chamadas sem verificação não são afetadas.
        val isSpoofedNumber = number.isNotBlank() && isVerificationFailed(callDetails)
        if (isSpoofedNumber) {
            result = result.copy(
                score   = result.score.coerceAtLeast(70),
                label   = if (result.score < 70) "Número possivelmente falsificado" else result.label,
                emoji   = if (result.score < 70) "🚨" else result.emoji,
                reasons = result.reasons +
                    "A operadora não confirmou que a ligação vem deste número (Origem Verificada)"
            )
        }

        // Bloqueio determinístico (sem somatória heurística de pontos):
        // só bloqueia por lista manual/comunitária, número exato confirmado de spam/golpe,
        // operadora identificada, 0303 ANATEL, faixa dedicada de central, rótulo do sistema
        // ou número reprovado na verificação de origem.
        val shouldBlock = when {
            isExplicitlyAllowed                              -> false // liberado manualmente pelo usuário
            isManuallyBlocked                                -> true  // lista manual ou comunitária (assinante)
            isConfirmedExactSpam     && isSubscribed         -> true  // número exato confirmado na base (assinante)
            blockIdentifiedCarrier                           -> true  // TIM/Vivo/Claro/Oi + toggle + acesso
            isAnatelTelemarketing    && blockTelemarketing   -> true  // 0303 ANATEL + toggle
            isConfirmedTelemarketing && blockTelemarketing   -> true  // base confirmada + toggle
            isSystemLabeledSpam      && blockTelemarketing   -> true  // label sistema + toggle
            isSpoofedNumber          && blockTelemarketing   -> true  // número falsificado + toggle
            else                                             -> false
        }

        respondToCall(
            callDetails,
            CallResponse.Builder()
                .setDisallowCall(shouldBlock)
                .setSilenceCall(shouldBlock)
                .setSkipCallLog(false)
                .setSkipNotification(shouldBlock)
                .build()
        )

        // Não oferecer bloqueio manual para uma ligação que já foi bloqueada.
        // Mantém apenas a notificação de bloqueio e remove eventual cartão anterior.
        if (shouldBlock)
            CallOverlayManager.dismiss(applicationContext)
        else if (PrefsHelper.isCallAlertsEnabled(this))
            CallOverlayManager.show(applicationContext, number, result)

        // ── Notificação na barra + fullScreenIntent → CallAlertActivity ───────────
        if (shouldBlock) showBlockedNotification(number, result)
        else if (PrefsHelper.isCallAlertsEnabled(this)) showAnalysisNotification(number, result)
    }

    private fun isVerificationFailed(callDetails: Call.Details): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && try {
            callDetails.callerNumberVerificationStatus == Connection.VERIFICATION_STATUS_FAILED
        } catch (e: Exception) {
            false
        }

    // ── Notificação: ligação bloqueada ────────────────────────────────────────
    private fun showBlockedNotification(number: String, result: PhoneAnalyzer.Result) {
        val nm = ensureChannels()
        val displayNumber = if (number.isBlank()) "Número oculto" else number
        val openIntent = openAppIntent(0)

        val notif = NotificationCompat.Builder(this, CHANNEL_BLOCKED)
            .setSmallIcon(R.drawable.ic_shield_alert)
            .setContentTitle("🚫 Ligação bloqueada — M&A Guardian")
            .setContentText("$displayNumber · ${result.label}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .setColor(0xFFDC2626.toInt())
            .setTimeoutAfter(30_000L)
            .build()

        nm.notify(NOTIF_BLOCKED, notif)
    }

    // ── Notificação: análise da ligação (não bloqueada) ───────────────────────
    private fun showAnalysisNotification(number: String, result: PhoneAnalyzer.Result) {
        val nm = ensureChannels()
        val displayNumber = if (number.isBlank()) "Número oculto" else number

        val (color, title) = when {
            result.score >= 45 -> 0xFFF59E0B.toInt() to "${result.emoji} ${result.label} — Risco ${result.score}%"
            result.score >= 25 -> 0xFF6B7280.toInt() to "${result.emoji} ${result.label}"
            else               -> 0xFF22C55E.toInt() to "✅ Ligação verificada — segura"
        }

        val bodyLines = buildString {
            append(displayNumber)
            if (result.reasons.isNotEmpty() && result.score >= 25)
                append("\n" + result.reasons.take(2).joinToString(" • "))
        }

        // ── fullScreenIntent → CallAlertActivity (aparece sobre tela de chamada) ──
        val alertIntent = Intent(this, com.maguardian.security.ui.CallAlertActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_HISTORY
            putExtra(com.maguardian.security.ui.CallAlertActivity.EXTRA_NUMBER, number)
            putExtra(com.maguardian.security.ui.CallAlertActivity.EXTRA_SCORE,  result.score)
            putExtra(com.maguardian.security.ui.CallAlertActivity.EXTRA_LABEL,  result.label)
            putExtra(com.maguardian.security.ui.CallAlertActivity.EXTRA_EMOJI,  result.emoji)
            putStringArrayListExtra(
                com.maguardian.security.ui.CallAlertActivity.EXTRA_REASONS,
                ArrayList(result.reasons)
            )
        }
        val fullScreenPi = PendingIntent.getActivity(
            this, number.hashCode() + 1,
            alertIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ANALYSIS)
            .setSmallIcon(R.drawable.ic_shield_alert)
            .setContentTitle(title)
            .setContentText(bodyLines)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyLines))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)   // lança CallAlertActivity sobre chamada
            .setColor(color)
            .setTimeoutAfter(if (result.score < 25) 15_000L else 90_000L)

        // Botão "Bloquear" na notificação — exclusivo para assinantes
        if (number.isNotBlank() && PrefsHelper.hasFullAccess(this) &&
            !PrefsHelper.isNumberBlocked(this, number)) {
            val blockPi = PendingIntent.getBroadcast(
                this,
                number.hashCode(),
                Intent(this, BlockCallReceiver::class.java).apply {
                    action = BlockCallReceiver.ACTION_BLOCK_NUMBER
                    putExtra(BlockCallReceiver.EXTRA_NUMBER, number)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(R.drawable.ic_shield_alert, "🚫 Bloquear", blockPi)
        }

        nm.notify(NOTIF_ANALYSIS, builder.build())
    }

    // ── Helpers ───────────────────────────────────────────────────────────────
    private fun ensureChannels(): NotificationManager {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_BLOCKED, "Ligações Bloqueadas", NotificationManager.IMPORTANCE_HIGH
            ).apply { enableVibration(true) })
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ANALYSIS, "Análise de Ligações", NotificationManager.IMPORTANCE_HIGH
            ).apply { enableVibration(false); setBypassDnd(true) })
        }
        return nm
    }

    private fun openAppIntent(reqCode: Int) = PendingIntent.getActivity(
        this, reqCode,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
}
