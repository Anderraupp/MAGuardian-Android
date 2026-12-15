package com.maguardian.security.util

import android.content.Context
import android.util.Log
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cliente HTTP leve para a API de bloqueios colaborativos do M&A Guardian.
 * Usa HttpURLConnection padrão — sem dependências extras.
 * Todas as chamadas são assíncronas (fire-and-forget ou com callback).
 */
object CommunityBlocksApi {

    private val executor = Executors.newSingleThreadExecutor()
    private const val TAG = "CommunityBlocksApi"
    private const val TIMEOUT_MS = 10_000

    /**
     * Reporta um número bloqueado manualmente para o servidor comunitário.
     * Fire-and-forget: falhas de rede são silenciosas (não impactam o usuário).
     */
    fun reportBlock(number: String) {
        if (number.isBlank()) return
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val safeNumber = number.trim().replace("\\", "").replace("\"", "")
                val url = URL("${AppConfig.COMMUNITY_BLOCKS_BASE_URL}/api/community-blocks")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    doOutput = true
                }
                OutputStreamWriter(conn.outputStream, "UTF-8").use { writer ->
                    writer.write("{\"number\":\"$safeNumber\"}")
                    writer.flush()
                }
                val code = conn.responseCode
                Log.d(TAG, "reportBlock($safeNumber) → HTTP $code")
            } catch (e: Exception) {
                Log.w(TAG, "reportBlock falhou (offline?): ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
    }

    /**
     * Baixa a lista comunitária de números bloqueados e salva localmente.
     * Chame periodicamente (ex: ao iniciar o serviço, 1x por hora).
     * [onDone] é chamado na thread de trabalho após a sincronização.
     */
    fun syncToLocal(context: Context, onDone: ((count: Int) -> Unit)? = null) {
        executor.execute {
            var count = 0
            var conn: HttpURLConnection? = null
            try {
                val url = URL("${AppConfig.COMMUNITY_BLOCKS_BASE_URL}/api/community-blocks?min=${AppConfig.COMMUNITY_BLOCK_MIN_REPORTS}")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json")
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    val numbers = parseNumbersArray(body)
                    if (numbers.isNotEmpty()) {
                        PrefsHelper.saveCommunityBlocks(context, numbers.toSet())
                        Log.d(TAG, "syncToLocal: ${numbers.size} números comunitários salvos")
                    }
                    count = numbers.size
                } else {
                    Log.w(TAG, "syncToLocal: HTTP ${conn.responseCode}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "syncToLocal falhou (offline?): ${e.message}")
            } finally {
                conn?.disconnect()
            }
            // Sempre avisa o fim (antes, uma resposta HTTP diferente de 200 não avisava).
            onDone?.invoke(count)
        }
    }

    private val syncInFlight = AtomicBoolean(false)

    /**
     * Atualiza a lista comunitária se já passou o intervalo de sincronização
     * (apenas para quem tem acesso completo). Antes, a lista só era baixada quando o
     * serviço de ligações era criado; como ele fica dias no ar, ela ficava desatualizada
     * e números denunciados por outros usuários continuavam tocando.
     */
    fun syncIfDue(context: Context) {
        val app = context.applicationContext
        if (!PrefsHelper.hasFullAccess(app) || !PrefsHelper.needsCommunitySync(app)) return
        if (!syncInFlight.compareAndSet(false, true)) return
        syncToLocal(app) { count ->
            syncInFlight.set(false)
            Log.d(TAG, "Lista comunitária: $count números")
        }
    }

    /**
     * Parser JSON mínimo para extrair o array "numbers" sem depender de biblioteca.
     * Resposta esperada: { "numbers": ["45999...", "11998...", ...], "total": N }
     */
    private fun parseNumbersArray(json: String): List<String> {
        val result = mutableListOf<String>()
        val match = Regex("\"numbers\"\\s*:\\s*\\[([^\\]]*)]").find(json) ?: return result
        val inner = match.groupValues[1]
        val items = Regex("\"([0-9]+)\"").findAll(inner)
        items.forEach { result.add(it.groupValues[1]) }
        return result
    }
}
