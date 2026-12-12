package com.maguardian.security.util

/**
 * Configurações globais do M&A Guardian.
 * Atualize API_BASE_URL com a URL do seu app Replit publicado (sem barra final).
 * Exemplo: "https://antivirus-ma.replit.app"
 */
object AppConfig {

    /**
     * URL base geral do app.
     */
    const val API_BASE_URL = "https://antivirus-m-a.replit.app"

    /**
     * URL dedicada do serviço gratuito (Cloudflare Workers + D1) para bloqueios comunitários.
     * Separada do painel administrativo e da base de ameaças.
     */
    const val COMMUNITY_BLOCKS_BASE_URL = "https://maguardian-community-blocks.anderalves2180.workers.dev"

    /** Administração separada da API colaborativa. Ativar o Worker antes de distribuir o APK. */
    const val ADMIN_BASE_URL = "https://maguardian-admin.anderalves2180.workers.dev"

    /** Um único bloqueio reportado já deve entrar na lista compartilhada. */
    const val COMMUNITY_BLOCK_MIN_REPORTS = 1

    /** Intervalo de sincronização da lista comunitária (6 horas em ms). */
    const val COMMUNITY_SYNC_INTERVAL_MS = 6 * 60 * 60 * 1000L
}
