package com.maguardian.security.util

import android.content.Context
import com.maguardian.security.data.MalwareDatabase
import org.json.JSONArray
import org.json.JSONObject

object PrefsHelper {

    private const val PREFS_NAME = "maguardian_prefs"
    // Catalog metadata is separate from threats, counters and the user's "Manter" list.
    fun getCatalogAttempt(ctx: Context): Long = prefs(ctx).getLong("catalog_attempt", 0)
    fun getCatalogAvailableVersion(ctx: Context): Int = prefs(ctx).getInt("catalog_available_version", 0)
    fun setCatalogAvailableVersion(ctx: Context, version: Int) =
        prefs(ctx).edit().putInt("catalog_available_version", version).apply()
    fun setCatalogAttempt(ctx: Context, time: Long) =
        prefs(ctx).edit().putLong("catalog_attempt", time).apply()
    fun getCatalogSuccess(ctx: Context): Long = prefs(ctx).getLong("catalog_success", 0)
    fun setCatalogSuccess(ctx: Context, time: Long) =
        prefs(ctx).edit().putLong("catalog_success", time).apply()
    fun getCatalogStatus(ctx: Context): String =
        prefs(ctx).getString("catalog_status", "Nenhuma atualização remota concluída.")!!
    fun setCatalogStatus(ctx: Context, status: String) =
        prefs(ctx).edit().putString("catalog_status", status).apply()
    private const val KEY_PROTECTION_ENABLED = "protection_enabled"
    private const val KEY_AUTO_REMOVE = "auto_remove"
    private const val KEY_NOTIFICATIONS = "notifications"
    private const val KEY_THREATS = "threats"
    private const val KEY_KEPT_PACKAGES = "kept_threat_packages"
    private const val KEY_TOTAL_FOUND = "total_threats_found"
    private const val KEY_TOTAL_REMOVED = "total_threats_removed"
    private const val KEY_LAST_THREAT_REMOVAL = "last_threat_removal"
    private const val REMOVED_COUNT_RESET_MS = 10 * 60 * 1000L
    private const val KEY_LAST_SCAN = "last_scan"
    private const val KEY_SCAN_COUNT = "scan_count"
    private const val SCAN_COUNT_LIMIT = 10
    private const val KEY_NOTIF_ASKED = "notif_permission_asked"
    private const val KEY_LAST_STATS_RESET   = "last_stats_reset"
    private const val KEY_SUBSCRIPTION_ACTIVE = "subscription_active"
    private const val KEY_TRIAL_NOTIF_COUNT  = "trial_notif_count"
    private const val KEY_LAST_TRIAL_POPUP   = "last_trial_popup"
    private const val KEY_TRIAL_ALARM_SET        = "trial_alarm_set"
    private const val KEY_BLOCK_TELEMARKETING    = "block_telemarketing"
    private const val KEY_TRIAL_START            = "trial_start_date"

    private const val STATS_RESET_INTERVAL_MS = 12 * 60 * 60 * 1000L // 12 horas
    private const val TRIAL_DURATION_MS       = 7 * 24 * 60 * 60 * 1000L // 7 dias

    fun hasAskedNotifPermission(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_NOTIF_ASKED, false)

    fun setNotifPermissionAsked(ctx: Context) =
        prefs(ctx).edit().putBoolean(KEY_NOTIF_ASKED, true).apply()

    /** true depois que o pedido do SISTEMA foi exibido ao menos uma vez (não só o aviso do app). */
    fun hasPromptedNotifPermission(ctx: Context): Boolean =
        prefs(ctx).getBoolean("notif_permission_prompted", false)

    fun setNotifPermissionPrompted(ctx: Context) =
        prefs(ctx).edit().putBoolean("notif_permission_prompted", true).apply()

    fun isProtectionEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PROTECTION_ENABLED, true)

    fun setProtectionEnabled(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_PROTECTION_ENABLED, enabled).apply()

    fun isAutoRemoveEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_AUTO_REMOVE, false)

    fun setAutoRemoveEnabled(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_AUTO_REMOVE, enabled).apply()

    fun isBlockTelemarketingEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_BLOCK_TELEMARKETING, false)

    // Default preserves the existing alert behaviour on upgrade.
    fun isCallAlertsEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean("call_alerts_enabled", true)

    fun setCallAlertsEnabled(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit().putBoolean("call_alerts_enabled", enabled).apply()

    fun setBlockTelemarketingEnabled(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_BLOCK_TELEMARKETING, enabled).apply()

    fun isNotificationsEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_NOTIFICATIONS, true)

    fun getTotalThreatsFound(ctx: Context): Int =
        prefs(ctx).getInt(KEY_TOTAL_FOUND, 0)

    @Synchronized
    fun getTotalThreatsRemoved(ctx: Context): Int {
        val prefs = prefs(ctx)
        val count = prefs.getInt(KEY_TOTAL_REMOVED, 0)
        if (count <= 0) return 0
        val now = System.currentTimeMillis()
        var lastRemoval = prefs.getLong(KEY_LAST_THREAT_REMOVAL, 0L)
        if (lastRemoval <= 0L) {
            // Existing installations already store the removal date in their history.
            val threats = getThreats(ctx)
            lastRemoval = (0 until threats.length())
                .map { threats.getJSONObject(it).optLong("removedAt", 0L) }
                .maxOrNull()?.takeIf { it > 0L } ?: now
            prefs.edit().putLong(KEY_LAST_THREAT_REMOVAL, lastRemoval).apply()
        }
        if (now - lastRemoval >= REMOVED_COUNT_RESET_MS) {
            prefs.edit().putInt(KEY_TOTAL_REMOVED, 0)
                .remove(KEY_LAST_THREAT_REMOVAL).apply()
            return 0
        }
        return count
    }

    @Synchronized
    fun getRemovedCountResetDelay(ctx: Context): Long {
        if (getTotalThreatsRemoved(ctx) == 0) return 0L
        val now = System.currentTimeMillis()
        val age = (now - prefs(ctx).getLong(KEY_LAST_THREAT_REMOVAL, now)).coerceAtLeast(0L)
        return (REMOVED_COUNT_RESET_MS - age).coerceAtLeast(0L)
    }

    fun getLastScan(ctx: Context): Long =
        prefs(ctx).getLong(KEY_LAST_SCAN, 0L)

    fun setLastScan(ctx: Context, time: Long) {
        prefs(ctx).edit().putLong(KEY_LAST_SCAN, time).apply()
        val source = if (ctx is android.app.Activity) "manual" else "automática"
        com.maguardian.security.data.ActivityJournal.record(ctx, "scan:$time:$source", "scan", time, source = source)
    }

    @Synchronized
    fun getScanCount(ctx: Context): Int {
        val count = prefs(ctx).getInt(KEY_SCAN_COUNT, 0)
        if (count in 0 until SCAN_COUNT_LIMIT) return count
        // Reset counts saved before the ten-scan cycle was introduced.
        prefs(ctx).edit().putInt(KEY_SCAN_COUNT, 0).apply()
        return 0
    }

    @Synchronized
    fun incrementScanCount(ctx: Context) {
        val count = (getScanCount(ctx) + 1) % SCAN_COUNT_LIMIT
        prefs(ctx).edit().putInt(KEY_SCAN_COUNT, count).apply()
    }

    @Synchronized
    fun saveThreat(ctx: Context, malware: MalwareDatabase.MalwareEntry) {
        val prefs = prefs(ctx)
        // O usuário reconheceu este app e escolheu mantê-lo.
        if (isThreatKept(ctx, malware.packageName) ||
            MalwareDatabase.isTrustedApp(malware.packageName)) return

        val threatsJson = prefs.getString(KEY_THREATS, "[]") ?: "[]"
        val arr = JSONArray(threatsJson)

        // Evita duplicatas: só salva se o package ainda não está na lista
        for (i in 0 until arr.length()) {
            val existing = arr.getJSONObject(i)
            if (existing.getString("packageName") == malware.packageName &&
                existing.getString("status") != "removed") {
                return
            }
        }

        val obj = JSONObject().apply {
            put("packageName", malware.packageName)
            put("appName", malware.appName)
            put("threatType", malware.threatType)
            put("severity", malware.severity)
            put("description", malware.description)
            put("detectedAt", System.currentTimeMillis())
            put("status", "detected")
        }
        arr.put(obj)

        val total = prefs.getInt(KEY_TOTAL_FOUND, 0) + 1
        prefs.edit()
            .putString(KEY_THREATS, arr.toString())
            .putInt(KEY_TOTAL_FOUND, total)
            .apply()
        val detectedAt = obj.getLong("detectedAt")
        com.maguardian.security.data.ActivityJournal.record(ctx,
            "found:${malware.packageName}:$detectedAt", "found", detectedAt, malware.appName)
    }

    /**
     * Retire only old permission-only warnings after a successful reassessment.
     * Preserve the full records locally; do not mark apps uninstalled, touch
     * Manter choices, or suppress a later catalog/behaviour detection.
     */
    @Synchronized
    internal fun archivePermissionOnlyFindings(ctx: Context, reassessedWithoutAlert: Set<String>) {
        if (reassessedWithoutAlert.isEmpty()) return
        val store = prefs(ctx)
        val active = JSONArray(store.getString(KEY_THREATS, "[]") ?: "[]")
        val retained = JSONArray()
        val archived = JSONArray(store.getString("permission_review_archive", "[]") ?: "[]")
        var changed = false
        for (i in 0 until active.length()) {
            val record = active.getJSONObject(i)
            val retire = com.maguardian.security.data.ManualScanReport.canArchiveLegacyPermissionReview(
                record.optString("packageName"),
                record.optString("status"),
                record.optString("description"),
                reassessedWithoutAlert
            )
            if (retire) {
                archived.put(record)
                changed = true
            } else retained.put(record)
        }
        if (changed) store.edit()
            .putString(KEY_THREATS, retained.toString())
            .putString("permission_review_archive", archived.toString())
            .apply()
    }

    @Synchronized
    fun markThreatRemoved(ctx: Context, packageName: String) {
        val prefs = prefs(ctx)
        val threatsJson = prefs.getString(KEY_THREATS, "[]") ?: "[]"
        val arr = JSONArray(threatsJson)
        val updated = JSONArray()
        var newlyRemoved = false

        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            if (obj.getString("packageName") == packageName &&
                obj.optString("status", "detected") == "detected") {
                obj.put("status", "removed")
                obj.put("removedAt", System.currentTimeMillis())
                com.maguardian.security.data.ActivityJournal.record(ctx,
                    "removed:$packageName:${obj.optLong("detectedAt")}", "removed",
                    obj.getLong("removedAt"), obj.optString("appName", packageName))
                newlyRemoved = true
            }
            updated.put(obj)
        }

        // Returning to the app and refreshing the list may report the same removal.
        if (!newlyRemoved) return
        val totalRemoved = getTotalThreatsRemoved(ctx) + 1
        prefs.edit()
            .putString(KEY_THREATS, updated.toString())
            .putInt(KEY_TOTAL_REMOVED, totalRemoved)
            .putLong(KEY_LAST_THREAT_REMOVAL, System.currentTimeMillis())
            .apply()
    }

    // Mesmo lock de saveThreat/markThreatRemoved: sem ele, uma detecção simultânea
    // podia sobrescrever a lista e perder a escolha "Manter" do usuário.
    @Synchronized
    fun markThreatKept(ctx: Context, packageName: String) {
        val prefs = prefs(ctx)
        val keptPackages = prefs.getStringSet(KEY_KEPT_PACKAGES, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        keptPackages.add(packageName)

        val threatsJson = prefs.getString(KEY_THREATS, "[]") ?: "[]"
        val arr = JSONArray(threatsJson)
        val updated = JSONArray()
        var keptThreats = 0

        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            if (obj.getString("packageName") == packageName) {
                if (obj.optString("status", "detected") == "detected") {
                    keptThreats++
                }
                obj.put("status", "kept")
                obj.put("keptAt", System.currentTimeMillis())
            }
            updated.put(obj)
        }

        val activeTotal = (prefs.getInt(KEY_TOTAL_FOUND, 0) - keptThreats).coerceAtLeast(0)
        prefs.edit()
            .putStringSet(KEY_KEPT_PACKAGES, keptPackages)
            .putString(KEY_THREATS, updated.toString())
            .putInt(KEY_TOTAL_FOUND, activeTotal)
            .apply()
    }

    fun isThreatKept(ctx: Context, packageName: String): Boolean =
        prefs(ctx).getStringSet(KEY_KEPT_PACKAGES, emptySet())
            ?.contains(packageName) == true

    @Synchronized
    fun getThreats(ctx: Context): JSONArray {
        val p = prefs(ctx)
        val arr = JSONArray(p.getString(KEY_THREATS, "[]") ?: "[]")
        var changed = false
        for (i in 0 until arr.length()) {
            val threat = arr.getJSONObject(i)
            if (threat.optString("status", "detected") == "detected" &&
                MalwareDatabase.isTrustedApp(threat.getString("packageName"))) {
                // Corrige alertas antigos, preservando o histórico e as escolhas.
                // Não equivale a desinstalar nem incrementa o contador Removidas.
                threat.put("status", "dismissed")
                threat.put("dismissedReason", "trusted_app")
                changed = true
            }
        }
        if (changed) p.edit().putString(KEY_THREATS, arr.toString()).apply()
        return arr
    }

    @Synchronized
    fun clearThreats(ctx: Context) =
        prefs(ctx).edit().putString(KEY_THREATS, "[]").apply()

    // ── Reset automático a cada 12 horas ──

    fun getLastStatsReset(ctx: Context): Long =
        prefs(ctx).getLong(KEY_LAST_STATS_RESET, 0L)

    /**
     * Zera contadores de ameaças, remoções, escaneamentos e histórico de ameaças detectadas.
     * Preserva configurações do usuário (proteção ativa, notificações, etc.).
     */
    @Synchronized
    fun resetStats(ctx: Context) {
        prefs(ctx).edit()
            .putInt(KEY_TOTAL_FOUND, 0)
            .putInt(KEY_TOTAL_REMOVED, 0)
            .remove(KEY_LAST_THREAT_REMOVAL)
            .putInt(KEY_SCAN_COUNT, 0)
            .putLong(KEY_LAST_SCAN, 0L)
            .putString(KEY_THREATS, "[]")
            .putLong(KEY_LAST_STATS_RESET, System.currentTimeMillis())
            .apply()
    }

    /**
     * Verifica se já passaram 12 horas desde o último reset e, se sim, reseta as estatísticas.
     * Retorna true se o reset foi executado (para o serviço limpar seu estado interno também).
     */
    fun maybeAutoReset(ctx: Context): Boolean {
        val lastReset = getLastStatsReset(ctx)
        val now = System.currentTimeMillis()
        if (lastReset == 0L || (now - lastReset) >= STATS_RESET_INTERVAL_MS) {
            resetStats(ctx)
            return true
        }
        return false
    }

    // ── Assinatura Google Play ──

    fun isSubscriptionActive(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SUBSCRIPTION_ACTIVE, false)

    fun setSubscriptionActive(ctx: Context, active: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_SUBSCRIPTION_ACTIVE, active).apply()

    // ── Trial de 7 dias ──

    /** Inicia o trial na primeira vez que o usuário abre o app. */
    fun initTrial(ctx: Context) {
        val p = prefs(ctx)
        if (p.getLong(KEY_TRIAL_START, 0L) == 0L) {
            p.edit().putLong(KEY_TRIAL_START, System.currentTimeMillis()).apply()
        }
    }

    fun getTrialStartDate(ctx: Context): Long =
        prefs(ctx).getLong(KEY_TRIAL_START, 0L)

    fun isTrialActive(ctx: Context): Boolean {
        val start = getTrialStartDate(ctx)
        if (start == 0L) return false
        return (System.currentTimeMillis() - start) < TRIAL_DURATION_MS
    }

    /** Dias restantes do trial (0 se expirado). */
    fun trialDaysRemaining(ctx: Context): Int {
        val start = getTrialStartDate(ctx)
        if (start == 0L) return 0
        val remaining = TRIAL_DURATION_MS - (System.currentTimeMillis() - start)
        return if (remaining > 0) ((remaining / (24 * 60 * 60 * 1000L)) + 1).toInt() else 0
    }

    fun hasFullAccess(ctx: Context): Boolean =
        isSubscriptionActive(ctx) || isTrialActive(ctx)

    // ── Alertas para não-assinantes ──

    fun getTrialNotifCount(ctx: Context): Int =
        prefs(ctx).getInt(KEY_TRIAL_NOTIF_COUNT, 0)

    fun incrementTrialNotifCount(ctx: Context) {
        val count = prefs(ctx).getInt(KEY_TRIAL_NOTIF_COUNT, 0) + 1
        prefs(ctx).edit().putInt(KEY_TRIAL_NOTIF_COUNT, count).apply()
    }

    fun getLastTrialPopup(ctx: Context): Long =
        prefs(ctx).getLong(KEY_LAST_TRIAL_POPUP, 0L)

    fun setLastTrialPopup(ctx: Context, time: Long) =
        prefs(ctx).edit().putLong(KEY_LAST_TRIAL_POPUP, time).apply()

    fun isTrialAlarmSet(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_TRIAL_ALARM_SET, false)

    fun setTrialAlarmSet(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_TRIAL_ALARM_SET, value).apply()

    // ── Lista de números bloqueados manualmente ────────────────────────────────
    private const val KEY_BLOCKED_NUMBERS = "blocked_numbers"
    private const val KEY_ALLOWED_NUMBERS = "allowed_numbers"

    /**
     * Normaliza qualquer formato de número para comparação segura:
     *   +5545991234567     →  45991234567
     *   +55045991234567    →  45991234567
     *   +5501545991234567  →  45991234567
     *   01545991234567     →  45991234567
     *   045991234567       →  45991234567
     *   5545991234567      →  45991234567
     *   45991234567        →  45991234567
     * Garante que bloqueio e desbloqueio funcionem independente do formato recebido
     * pelo CallScannerService (E.164) ou CallMonitorService (local).
     */
    fun normalizeForBlock(number: String): String {
        var digits = number.filter { it.isDigit() }
        if (digits.startsWith("55") && digits.length >= 12) {
            digits = digits.substring(2)
        }
        if (digits.startsWith("0") && digits.length in 13..14) {
            digits = digits.substring(3)
        } else if (digits.startsWith("0") && digits.length >= 11) {
            digits = digits.substring(1)
        }
        return digits
    }

    private fun numbersMatch(a: String, b: String): Boolean {
        val na = normalizeForBlock(a)
        val nb = normalizeForBlock(b)
        if (na.isBlank() || nb.isBlank()) return false
        if (na == nb) return true
        // Permite casar número digitado sem DDD (8–9 dígitos) com número recebido com DDD (10–11 dígitos)
        if (na.length in 8..9 && nb.length == na.length + 2 && nb.endsWith(na)) return true
        if (nb.length in 8..9 && na.length == nb.length + 2 && na.endsWith(nb)) return true
        return false
    }

    fun getBlockedNumbers(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_BLOCKED_NUMBERS, emptySet())?.toSet() ?: emptySet()

    fun getAllowedNumbers(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_ALLOWED_NUMBERS, emptySet())?.toSet() ?: emptySet()

    fun isNumberAllowed(ctx: Context, number: String): Boolean {
        val normalized = normalizeForBlock(number)
        if (normalized.isBlank()) return false
        return getAllowedNumbers(ctx).any { numbersMatch(it, normalized) }
    }

    fun blockNumber(ctx: Context, number: String) {
        val normalized = normalizeForBlock(number)
        if (normalized.isBlank()) return
        val editor = prefs(ctx).edit()
        val current = getBlockedNumbers(ctx).toMutableSet()
        current.add(normalized)
        editor.putStringSet(KEY_BLOCKED_NUMBERS, current)
        val allowed = getAllowedNumbers(ctx).toMutableSet()
        if (allowed.removeAll { numbersMatch(it, normalized) }) {
            editor.putStringSet(KEY_ALLOWED_NUMBERS, allowed)
        }
        editor.commit()
    }

    fun unblockNumber(ctx: Context, number: String) {
        val normalized = normalizeForBlock(number)
        if (normalized.isBlank()) return
        val editor = prefs(ctx).edit()
        val current = getBlockedNumbers(ctx).toMutableSet()
        current.removeAll { numbersMatch(it, normalized) }
        editor.putStringSet(KEY_BLOCKED_NUMBERS, current)
        val community = getCommunityBlocks(ctx).toMutableSet()
        if (community.removeAll { numbersMatch(it, normalized) }) {
            editor.putStringSet(KEY_COMMUNITY_BLOCKS, community)
        }
        editor.commit()
    }

    /**
     * Desbloqueia e libera explicitamente o número, impedindo que regras automáticas
     * ou futuras sincronizações comunitárias voltem a bloqueá-lo até novo bloqueio manual.
     */
    fun allowNumber(ctx: Context, number: String) {
        val normalized = normalizeForBlock(number)
        if (normalized.isBlank()) return
        val editor = prefs(ctx).edit()
        val current = getBlockedNumbers(ctx).toMutableSet()
        current.removeAll { numbersMatch(it, normalized) }
        editor.putStringSet(KEY_BLOCKED_NUMBERS, current)
        val community = getCommunityBlocks(ctx).toMutableSet()
        if (community.removeAll { numbersMatch(it, normalized) }) {
            editor.putStringSet(KEY_COMMUNITY_BLOCKS, community)
        }
        val allowed = getAllowedNumbers(ctx).toMutableSet()
        allowed.add(normalized)
        editor.putStringSet(KEY_ALLOWED_NUMBERS, allowed)
        editor.commit()
    }

    /**
     * Verifica se o número está na lista manual OU na lista comunitária baixada do servidor.
     * Normaliza o número antes de comparar (E.164, local com 0, sem prefixo — tudo equivalente).
     */
    fun isNumberBlocked(ctx: Context, number: String): Boolean {
        val normalized = normalizeForBlock(number)
        if (normalized.isBlank()) return false
        if (isNumberAllowed(ctx, normalized)) return false
        return getBlockedNumbers(ctx).any { numbersMatch(it, normalized) } ||
            getCommunityBlocks(ctx).any { numbersMatch(it, normalized) }
    }

    // ── Lista comunitária baixada do servidor ──────────────────────────────────
    private const val KEY_COMMUNITY_BLOCKS   = "community_blocks_cache"
    private const val KEY_COMMUNITY_SYNC_AT  = "community_sync_at"

    fun getCommunityBlocks(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_COMMUNITY_BLOCKS, emptySet()) ?: emptySet()

    fun saveCommunityBlocks(ctx: Context, numbers: Set<String>) {
        prefs(ctx).edit().putStringSet(KEY_COMMUNITY_BLOCKS, numbers).apply()
        prefs(ctx).edit().putLong(KEY_COMMUNITY_SYNC_AT, System.currentTimeMillis()).apply()
    }

    /** Retorna true se o intervalo de sincronização já passou (precisa sincronizar de novo). */
    fun needsCommunitySync(ctx: Context): Boolean {
        val lastSync = prefs(ctx).getLong(KEY_COMMUNITY_SYNC_AT, 0L)
        return (System.currentTimeMillis() - lastSync) >= AppConfig.COMMUNITY_SYNC_INTERVAL_MS
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
