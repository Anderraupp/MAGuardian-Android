package com.maguardian.security.billing

import android.app.Activity
import android.content.Context
import android.util.Log
import com.android.billingclient.api.*
import com.maguardian.security.util.PrefsHelper
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/**
 * Gerencia toda a comunicação com o Google Play Billing.
 * Plano único: mensal (R$ 9,90/mês), sem período de teste.
 */
class BillingManager(
    private val context: Context,
    private val onStatusChanged: (isActive: Boolean) -> Unit
) : PurchasesUpdatedListener {

    companion object {
        private const val TAG = "BillingManager"

        /** ID do produto criado no Google Play Console */
        const val SKU_MONTHLY = "ma_guardian_mensal"
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var connecting = false
    // Tokens já confirmados (ou em confirmação) nesta instância: evita repetir o acknowledge.
    private val acknowledgedTokens = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    val billingClient: BillingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
        )
        .build()

    var monthlyDetails: ProductDetails? = null
        private set

    // ── Conexão ──────────────────────────────────────────────────────────────

    fun connect(onReady: (() -> Unit)? = null) {
        if (!scope.isActive) return
        if (billingClient.isReady) {
            scope.launch {
                loadProducts()
                refreshStatus()
                withContext(Dispatchers.Main) { onReady?.invoke() }
            }
            return
        }
        if (connecting) return
        connecting = true

        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                connecting = false
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    Log.i(TAG, "Billing conectado com sucesso")
                    scope.launch {
                        loadProducts()
                        refreshStatus()
                        withContext(Dispatchers.Main) { onReady?.invoke() }
                    }
                } else {
                    Log.w(TAG, "Erro ao conectar billing: ${result.debugMessage}")
                    // Avisa a UI mesmo em falha para não bloquear o botão indefinidamente
                    scope.launch(Dispatchers.Main) { onReady?.invoke() }
                }
            }

            override fun onBillingServiceDisconnected() {
                connecting = false
                Log.w(TAG, "Billing desconectado — reconectando...")
                connect(onReady)
            }
        })
    }

    // ── Produto ───────────────────────────────────────────────────────────────

    private suspend fun loadProducts() {
        val productList = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(SKU_MONTHLY)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        )
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        val details = suspendCancellableCoroutine<List<ProductDetails>> { continuation ->
            billingClient.queryProductDetailsAsync(params) { billingResult, queryResult ->
                val products = if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    queryResult.productDetailsList
                } else {
                    Log.w(TAG, "Erro ao carregar produtos: ${billingResult.debugMessage}")
                    emptyList()
                }
                if (continuation.isActive) continuation.resume(products)
            }
        }
        monthlyDetails = details.firstOrNull { it.productId == SKU_MONTHLY }
        Log.i(TAG, "Produto mensal carregado: ${monthlyDetails != null}")
    }

    // ── Status da assinatura ──────────────────────────────────────────────────

    /** Revalida o acesso ao retornar à tela, sem recarregar os produtos já disponíveis. */
    fun refreshOnResume() {
        if (!scope.isActive || connecting) return
        if (billingClient.isReady) {
            scope.launch { refreshStatus() }
        } else {
            connect()
        }
    }

    suspend fun refreshStatus(): Boolean {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        val result = suspendCancellableCoroutine<Pair<BillingResult, List<Purchase>>> { continuation ->
            billingClient.queryPurchasesAsync(params) { billingResult, purchaseList ->
                if (continuation.isActive) continuation.resume(billingResult to purchaseList)
            }
        }
        // O Google Play reembolsa e cancela automaticamente, após 3 dias, uma assinatura
        // que nunca foi confirmada. Se o app fechou ou a rede caiu logo após a compra,
        // o acknowledge de onPurchasesUpdated não aconteceu: confirma aqui na revalidação.
        if (result.first.responseCode == BillingClient.BillingResponseCode.OK) {
            result.second.forEach { acknowledgeIfNeeded(it) }
        }
        return withContext(Dispatchers.Main) {
            applyStatusQueryResult(result.first, result.second)
        }
    }

    /** Executado na main thread; falha de consulta não é confirmação de perda do acesso. */
    internal fun applyStatusQueryResult(result: BillingResult, purchases: List<Purchase>): Boolean {
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            Log.w(TAG, "Erro ao consultar assinatura: ${result.debugMessage}")
            return PrefsHelper.isSubscriptionActive(context)
        }
        val active = purchases.any { purchase ->
            purchase.purchaseState == Purchase.PurchaseState.PURCHASED
        }
        PrefsHelper.setSubscriptionActive(context, active)
        onStatusChanged(active)
        return active
    }

    // ── Compra ───────────────────────────────────────────────────────────────

    fun purchase(activity: Activity) {
        val details = monthlyDetails ?: run {
            Log.w(TAG, "Produto ainda não carregado")
            return
        }
        val offerToken = details.subscriptionOfferDetails
            ?.firstOrNull()?.offerToken ?: run {
            Log.w(TAG, "Nenhum offerToken disponível")
            return
        }

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(
                listOf(
                    BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(details)
                        .setOfferToken(offerToken)
                        .build()
                )
            )
            .build()

        billingClient.launchBillingFlow(activity, flowParams)
    }

    // ── Callback de atualização de compra ─────────────────────────────────────

    override fun onPurchasesUpdated(result: BillingResult, purchases: MutableList<Purchase>?) {
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                purchases?.forEach { purchase -> acknowledgeIfNeeded(purchase) }
                scope.launch { refreshStatus() }
            }
            BillingClient.BillingResponseCode.USER_CANCELED ->
                Log.i(TAG, "Compra cancelada pelo usuário")
            else ->
                Log.w(TAG, "Erro na compra (${result.responseCode}): ${result.debugMessage}")
        }
    }

    // ── Confirmação (acknowledge) ─────────────────────────────────────────────

    private fun acknowledgeIfNeeded(purchase: Purchase) {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED || purchase.isAcknowledged) return
        // Um token por vez; se a confirmação falhar, o token é liberado para nova tentativa.
        if (!acknowledgedTokens.add(purchase.purchaseToken)) return
        scope.launch { acknowledge(purchase) }
    }

    private suspend fun acknowledge(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        val result = suspendCancellableCoroutine<BillingResult> { continuation ->
            billingClient.acknowledgePurchase(params) { billingResult ->
                if (continuation.isActive) continuation.resume(billingResult)
            }
        }
        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
            Log.i(TAG, "Compra confirmada: ${purchase.products}")
            refreshStatus()
        } else {
            Log.w(TAG, "Falha ao confirmar compra (${result.responseCode}): ${result.debugMessage}")
            // Permite nova tentativa na próxima revalidação (onResume / reconexão).
            acknowledgedTokens.remove(purchase.purchaseToken)
        }
    }

    // ── Recarregar produto e comprar (retry) ──────────────────────────────────

    fun reloadAndPurchase(activity: Activity, onReady: (Boolean) -> Unit) {
        scope.launch {
            loadProducts()
            withContext(Dispatchers.Main) {
                val details = monthlyDetails
                if (details == null) {
                    onReady(false)
                    return@withContext
                }
                onReady(true)
                purchase(activity)
            }
        }
    }

    // ── Restaurar compras ─────────────────────────────────────────────────────

    fun restorePurchases(onResult: (Boolean) -> Unit) {
        scope.launch {
            val active = refreshStatus()
            withContext(Dispatchers.Main) { onResult(active) }
        }
    }

    // ── Preço formatado ───────────────────────────────────────────────────────

    fun getMonthlyPrice(): String =
        monthlyDetails?.subscriptionOfferDetails
            ?.firstOrNull()?.pricingPhases?.pricingPhaseList
            ?.lastOrNull()?.formattedPrice ?: "R$ 9,99"

    fun offerPresentation(): PlayOfferPresentation? = PlayOfferPresentation.from(monthlyDetails)

    fun destroy() {
        scope.cancel()
        if (billingClient.isReady) billingClient.endConnection()
    }
}
