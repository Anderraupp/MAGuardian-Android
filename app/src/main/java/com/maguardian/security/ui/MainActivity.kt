package com.maguardian.security.ui

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.StorageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.storage.StorageManager
import android.util.Log
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.maguardian.security.R
import com.maguardian.security.billing.BillingManager
import com.maguardian.security.data.MalwareDatabase
import com.maguardian.security.data.ManualScanReport
import com.maguardian.security.data.ThreatCatalog
import com.maguardian.security.data.ThreatCatalogUpdater
import com.maguardian.security.receiver.TrialAlertReceiver
import com.maguardian.security.service.PopupDetectorService
import com.maguardian.security.util.PermissionHelper
import com.maguardian.security.util.PrefsHelper
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.google.android.material.snackbar.Snackbar
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        const val TAG             = "MainActivity"
        const val COLOR_RED       = 0xFFDC2626.toInt()
        const val COLOR_YELLOW    = 0xFFF59E0B.toInt()
        const val REQ_PHONE_STATE = 9002
        const val REQ_APP_UPDATE  = 9003
    }

    private lateinit var appUpdateManager: AppUpdateManager

    private val installStateListener = InstallStateUpdatedListener { state ->
        if (state.installStatus() == InstallStatus.DOWNLOADED) {
            showInstallSnackbar()
        }
    }

    private val pendingUninstall = mutableSetOf<String>()
    private val pulseAnimators = mutableMapOf<Int, ValueAnimator>()
    private val removedCountHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val removedCountReset = Runnable { refreshUI() }
    private var screenResumed = false
    private val catalogUpdateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val catalogUpdateTask = object : Runnable {
        override fun run() {
            if (!screenResumed) return
            ThreatCatalogUpdater.update(this@MainActivity)
            catalogUpdateHandler.postDelayed(this,
                ThreatCatalogUpdater.nextCheckDelay(this@MainActivity))
        }
    }

    // ── Assinatura ───────────────────────────────────────────────────────────
    private lateinit var billing: BillingManager

    private val subscriptionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            // Usuário assinou — recarrega UI
            refreshUI()
        }
    }

    private fun requireSubscription(action: () -> Unit) {
        if (PrefsHelper.hasFullAccess(this)) {
            action()
        } else {
            subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
        }
    }

    private fun requireSubscriptionToUninstall(pkg: String) {
        requireSubscription {
            pendingUninstall.add(pkg)
            startActivity(Intent(Intent.ACTION_DELETE).apply {
                data = android.net.Uri.parse("package:$pkg")
            })
        }
    }
    // ────────────────────────────────────────────────────────────────────────

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, "✓ Notificações ativadas! Você será alertado sobre ameaças.", Toast.LENGTH_LONG).show()
            checkUpdateNotification()
        }
    }

    private val threatReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "com.maguardian.security.THREAT_DETECTED" || intent.action == ThreatCatalogUpdater.UPDATED) {
                refreshUI()
                showCatalogStatus()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        GuardianAppearance.apply(this)
        super.onCreate(savedInstanceState)
        ScreenInsets.configure(window)
        setContentView(R.layout.activity_main)
        ScreenInsets.apply(this, light = GuardianAppearance.isLight(this))
        GuardianNavigation.bind(this, canChangeAppearance = { !isScanning }) {
            subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
        }
        setupUI()
        GuardianTools.bind(this, { showPermissionsDialog() }, { requestPhonePermissionAndSetup() }, { !isScanning })
        findViewById<View>(R.id.tvStatusBadge).setOnClickListener {
            subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
        }
        GuardianNavigation.selectMain(this, savedInstanceState?.getBoolean("guardian_tools")
            ?: intent.getBooleanExtra(GuardianNavigation.TOOLS, false))
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (findViewById<View>(R.id.guardianToolsContent).visibility == View.VISIBLE)
                    GuardianNavigation.selectMain(this@MainActivity, false)
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
        GuardianNotices.bind(this) {
            subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
        }
        setupCatalogUI()
        com.maguardian.security.util.CatalogAdmin.acceptActivation(this, intent?.data)
        val adminButton = findViewById<Button>(R.id.btnCatalogAdmin)
        adminButton.visibility = View.GONE
        adminButton.setOnClickListener {
            com.maguardian.security.util.CatalogAdmin.manage(this)
        }
        // Discovery shortcut only: server-side authorization remains mandatory.
        var adminTitleTaps = 0
        val adminShortcut = View.OnClickListener {
            adminTitleTaps++
            if (adminTitleTaps == 5) {
                adminTitleTaps = 0
                adminButton.visibility = View.VISIBLE
                adminButton.performClick()
            }
        }
        findViewById<TextView>(R.id.tvAppTitle).setOnClickListener(adminShortcut)
        findViewById<View>(R.id.ivGuardianLogo).setOnClickListener(adminShortcut)
        findViewById<Button>(R.id.btnRequestDataDeletion).setOnClickListener {
            com.maguardian.security.util.PrivacyRequests.show(this)
        }
        findViewById<Button>(R.id.btnLearnAboutGuardian).setOnClickListener {
            val website = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://guardian.meacelulareseacessorios.com.br/")
            ).addCategory(Intent.CATEGORY_BROWSABLE)
            try {
                startActivity(website)
            } catch (_: android.content.ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Nenhum navegador disponível para abrir o site.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        initBilling()
        checkPermissionsAndStart()
        checkAndRequestNotifPermission()
        scheduleTrialAlertsIfNeeded()
        showTrialExpirationReminderIfNeeded()
        initAppUpdate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(GuardianNavigation.TOOLS))
            GuardianNavigation.selectMain(this, intent.getBooleanExtra(GuardianNavigation.TOOLS, false))
        if (com.maguardian.security.util.CatalogAdmin.acceptActivation(this, intent.data)) refreshUI()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("guardian_tools", findViewById<View>(R.id.guardianToolsContent).visibility == View.VISIBLE)
        super.onSaveInstanceState(outState)
    }

    private fun initAppUpdate() {
        appUpdateManager = AppUpdateManagerFactory.create(this)
        appUpdateManager.registerListener(installStateListener)
        appUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
            com.maguardian.security.util.AppUpdateNotifier.handle(this, info)
            GuardianNotices.refresh(this)
            if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE
                && info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
            ) {
                showUpdateDialog(info)
            }
        }
    }

    private fun checkUpdateNotification() {
        if (!::appUpdateManager.isInitialized) return
        appUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                com.maguardian.security.util.AppUpdateNotifier.handle(this, info)
                GuardianNotices.refresh(this)
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "Google Play não informou atualização disponível", error)
            }
    }

    private fun setupCatalogUI() {
        showCatalogStatus()
        val details = findViewById<View>(R.id.layoutCatalogDetails)
        val detailsButton = findViewById<Button>(R.id.btnCatalogDetails)
        detailsButton.setOnClickListener {
            val expand = details.visibility != View.VISIBLE
            details.visibility = if (expand) View.VISIBLE else View.GONE
            detailsButton.text = if (expand) "Ocultar detalhes" else "Ver detalhes"
        }
        findViewById<Button>(R.id.btnUpdateCatalog).setOnClickListener {
            val button = findViewById<Button>(R.id.btnUpdateCatalog)
            button.isEnabled = false
            val feedback = findViewById<TextView>(R.id.tvCatalogUpdateFeedback)
            feedback.visibility = View.VISIBLE
            feedback.text = "Verificando atualização..."
            findViewById<TextView>(R.id.tvCatalogSummary).text = "Verificando atualização..."
            findViewById<TextView>(R.id.tvCatalogStatus).text = "Verificando atualização..."
            ThreatCatalogUpdater.update(this, manual = true, done = { status ->
                if (!isFinishing && !isDestroyed) {
                    showCatalogStatus()
                    feedback.text = status
                    Toast.makeText(this, status, Toast.LENGTH_LONG).show()
                }
            })
        }
        findViewById<TextView>(R.id.btnCatalogSources).apply {
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
        }.setOnClickListener {
            // License text is included in the app for offline access.
            val notices = ThreatCatalog.snapshot()?.notices?.takeIf { it.isNotEmpty() }?.joinToString("\n\n-----\n\n")
                ?: assets.open("threat-catalog-notices.txt").bufferedReader().use { it.readText() }
            android.app.AlertDialog.Builder(this)
                .setTitle("Fontes e licenças dos indicadores")
                .setMessage(notices)
                .setPositiveButton("Fechar", null)
                .show()
        }
    }

    private fun showCatalogStatus() {
        val base = ThreatCatalog.snapshot()
        val last = PrefsHelper.getCatalogSuccess(this)
        val date = if (last > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(last)) else "ainda não concluída"
        val status = PrefsHelper.getCatalogStatus(this)
        val pending = ThreatCatalogUpdater.hasPendingUpdate(this)
        val updating = ThreatCatalogUpdater.isUpdating()
        findViewById<Button>(R.id.btnUpdateCatalog).apply {
            visibility = View.VISIBLE
            isEnabled = !updating
        }
        findViewById<TextView>(R.id.tvCatalogUpdateFeedback).apply {
            if (updating) {
                visibility = View.VISIBLE
                text = "Verificando atualização..."
            } else if (visibility == View.VISIBLE) {
                text = status
            }
        }
        findViewById<TextView>(R.id.tvCatalogSummary).text = when {
            pending && updating -> "Nova base disponível — atualizando..."
            pending -> "Nova base disponível para atualizar."
            status.startsWith("Falha") -> "Falha ao atualizar — base offline preservada."
            last > 0 -> "Última verificação: $date"
            else -> "Base offline disponível."
        }
        findViewById<TextView>(R.id.tvCatalogStatus).text =
            "Base embarcada disponível offline.\n" +
            (base?.let { "Catálogo v${it.version}: ${it.indicators.size} indicadores revisados.\n" } ?: "") +
            "Última verificação bem-sucedida: $date\n${PrefsHelper.getCatalogStatus(this)}"
    }

    private fun showUpdateDialog(info: AppUpdateInfo) {
        // A resposta do Google Play pode chegar depois que a tela foi fechada:
        // abrir um diálogo numa Activity destruída derruba o app (BadTokenException).
        if (isFinishing || isDestroyed) return
        android.app.AlertDialog.Builder(this)
            .setTitle("🔄 Nova Atualização Disponível")
            .setMessage("Uma nova versão do M&A Guardian está disponível com melhorias e correções de segurança. Deseja atualizar agora?")
            .setPositiveButton("Atualizar Agora") { _, _ ->
                try {
                    appUpdateManager.startUpdateFlowForResult(
                        info, AppUpdateType.FLEXIBLE, this, REQ_APP_UPDATE
                    )
                } catch (e: Exception) {
                    // Informação de atualização expirada/já usada ou Play indisponível.
                    Log.w(TAG, "Não foi possível iniciar a atualização", e)
                    Toast.makeText(this, "Não foi possível iniciar a atualização. Tente pela Play Store.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Depois", null)
            .show()
    }

    private fun showInstallSnackbar() {
        if (isFinishing || isDestroyed) return
        Snackbar.make(
            findViewById(android.R.id.content),
            "✅ Atualização baixada! Reinicie para aplicar.",
            Snackbar.LENGTH_INDEFINITE
        ).setAction("Reiniciar Agora") {
            appUpdateManager.completeUpdate()
        }.show()
    }

    private fun initBilling() {
        billing = BillingManager(this) {
            refreshUI()
        }
        billing.connect { refreshUI() }
    }

    private fun showTrialExpirationReminderIfNeeded() {
        if (PrefsHelper.isSubscriptionActive(this)) return
        val start = PrefsHelper.getTrialStartDate(this)
        if (start == 0L) return // trial ainda não foi ativado — aguarda o scan
        val daysLeft = PrefsHelper.trialDaysRemaining(this)
        if (daysLeft in 1..2) {
            android.app.AlertDialog.Builder(this)
                .setTitle("⏳ Trial expira em $daysLeft dia(s)!")
                .setMessage("Seu período gratuito está acabando.\n\nAssine agora por R\$9,99/mês e continue com toda a proteção ativa.")
                .setPositiveButton("Assinar Agora") { _, _ ->
                    subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
                }
                .setNegativeButton("Depois", null)
                .show()
        } else if (!PrefsHelper.isTrialActive(this)) {
            android.app.AlertDialog.Builder(this)
                .setTitle("🔓 Trial Expirado")
                .setMessage("Seu período gratuito de 7 dias chegou ao fim.\n\nAssine o M&A Guardian Premium por R\$9,99/mês para continuar protegido.")
                .setPositiveButton("Assinar Agora") { _, _ ->
                    subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    private fun activateTrial() {
        PrefsHelper.initTrial(this)
        refreshUI()
        android.app.AlertDialog.Builder(this)
            .setTitle("🎉 7 Dias Grátis Ativados!")
            .setMessage(
                "Proteção completa ativada por 7 dias!\n\n" +
                "✅ Proteção em tempo real\n" +
                "✅ Remoção de ameaças\n" +
                "✅ Bloqueio de links suspeitos\n" +
                "✅ Proteção contra chamadas fraudulentas\n\n" +
                "Após 7 dias, assine por apenas R\$9,99/mês para continuar protegido."
            )
            .setPositiveButton("Entendido!") { _, _ -> }
            .show()
    }

    override fun onDestroy() {
        removedCountHandler.removeCallbacks(removedCountReset)
        catalogUpdateHandler.removeCallbacks(catalogUpdateTask)
        super.onDestroy()
        if (::billing.isInitialized) billing.destroy()
        if (::appUpdateManager.isInitialized) appUpdateManager.unregisterListener(installStateListener)
    }

    override fun onResume() {
        super.onResume()
        if (GuardianAppearance.refreshIfChanged(this)) return
        if (::billing.isInitialized) billing.refreshOnResume()
        screenResumed = true
        showCatalogStatus()

        // Verifica se uma atualização já foi baixada e aguarda instalação
        if (::appUpdateManager.isInitialized) {
            appUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
                com.maguardian.security.util.AppUpdateNotifier.handle(this, info)
                GuardianNotices.refresh(this)
                if (info.installStatus() == InstallStatus.DOWNLOADED) {
                    showInstallSnackbar()
                }
            }
        }

        // Reset automático de 12 horas — limpa histórico se o prazo expirou
        PrefsHelper.maybeAutoReset(this)

        // Ao voltar ao app (ex: depois de conceder permissão nas Configurações),
        // inicia o serviço silenciosamente se as permissões agora estão concedidas.
        // Não mostra diálogo aqui — isso só acontece em checkPermissionsAndStart().
        maybeStartServiceSilently()

        // Verifica quais apps pendentes de desinstalação foram realmente removidos
        val iter = pendingUninstall.iterator()
        while (iter.hasNext()) {
            val pkg = iter.next()
            val stillInstalled = try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (e: Exception) { false }
            if (!stillInstalled) {
                PrefsHelper.markThreatRemoved(this, pkg)
                iter.remove()
                Toast.makeText(this, "✓ App removido com sucesso!", Toast.LENGTH_SHORT).show()
            }
        }
        // Garante que o CallMonitorService está rodando se a role de triagem está ativa,
        // independentemente de assinatura. Pode ter sido morto pelo sistema.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(android.app.role.RoleManager::class.java)
            if (roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_SCREENING)) {
                com.maguardian.security.service.CallMonitorService.start(this)
            }
        }

        refreshUI()
        updateCallScannerButton()
        GuardianTools.refresh(this)
        refreshCacheInfo()
        maybeShowTrialPopup()
        val filter = IntentFilter("com.maguardian.security.THREAT_DETECTED").apply {
            addAction(ThreatCatalogUpdater.UPDATED)
            addAction(com.maguardian.security.data.ActivityJournal.UPDATED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(threatReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(threatReceiver, filter)
        }
        catalogUpdateHandler.removeCallbacks(catalogUpdateTask)
        catalogUpdateTask.run()
    }

    override fun onPause() {
        screenResumed = false
        removedCountHandler.removeCallbacks(removedCountReset)
        catalogUpdateHandler.removeCallbacks(catalogUpdateTask)
        super.onPause()
        runCatching { unregisterReceiver(threatReceiver) }
        stopAllPulses()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 9001) {
            updateCallScannerButton()
            if (resultCode == RESULT_OK) {
                Toast.makeText(this, "✅ Proteção de ligações ativada!", Toast.LENGTH_SHORT).show()
            }
        }
        if (requestCode == REQ_APP_UPDATE && resultCode != RESULT_OK) {
            Log.w(TAG, "Atualização cancelada ou falhou (resultCode=$resultCode)")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PHONE_STATE) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                onPhonePermissionGranted()
            } else {
                Toast.makeText(
                    this,
                    "Permissão necessária para monitorar ligações em todas as versões Android.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupUI() {
        val btnScan = findViewById<Button>(R.id.btnScan)
        val btnToggle = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.btnToggle)
        val btnClearThreats = findViewById<Button>(R.id.btnClearThreats)
        val btnPermissions = findViewById<Button>(R.id.btnPermissions)

        btnScan.setOnClickListener { runManualScan() }
        btnClearThreats.setOnClickListener {
            requireSubscription {
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Limpar registros de ameaças?")
                    .setMessage("Remove a lista de resultados atual, sem desinstalar aplicativos. O histórico de análises e suas configurações serão preservados.")
                    .setPositiveButton("Limpar registros") { _, _ -> PrefsHelper.clearThreats(this); refreshUI() }
                    .setNegativeButton("Cancelar", null).show()
            }
        }
        btnPermissions.setOnClickListener { showPermissionsDialog() }
        btnToggle.setOnClickListener {
            // A click changes CompoundButton's visual state before the entitlement
            // check. Restore the real state; only the existing action may change it.
            refreshUI()
            requireSubscription { toggleProtection() }
        }

        val btnCleanCache = findViewById<Button>(R.id.btnCleanCache)
        btnCleanCache.setOnClickListener { runCacheClean() }

        val btnAppCache = findViewById<Button>(R.id.btnAppCache)
        btnAppCache.setOnClickListener { showAppCacheDialog() }

        val btnLinkChecker = findViewById<Button>(R.id.btnLinkChecker)
        btnLinkChecker.setOnClickListener {
            startActivity(Intent(this, LinkCheckerActivity::class.java))
        }

        val btnCallScanner = findViewById<Button>(R.id.btnCallScanner)
        btnCallScanner.setOnClickListener { requestPhonePermissionAndSetup() }
        updateCallScannerButton()

        // Toggle: Bloquear Telemarketing / Cobrança
        val switchBlock = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.switchBlockTelemarketing)
        val tvBlockStatus = findViewById<TextView>(R.id.tvBlockTelemarketingStatus)
        val isBlocking = PrefsHelper.isBlockTelemarketingEnabled(this)
        switchBlock.isChecked = isBlocking
        updateBlockTelemarketingStatus(tvBlockStatus, isBlocking)
        switchBlock.setOnCheckedChangeListener { _, checked ->
            // Bloqueio de telemarketing é exclusivo para assinantes
            if (checked && !PrefsHelper.hasFullAccess(this)) {
                switchBlock.isChecked = false
                Toast.makeText(
                    this,
                    "🔒 Bloqueio de telemarketing é exclusivo para assinantes M&A Guardian Premium",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnCheckedChangeListener
            }

            PrefsHelper.setBlockTelemarketingEnabled(this, checked)
            updateBlockTelemarketingStatus(tvBlockStatus, checked)
            if (checked) {
                // Verifica se a role de triagem está ativa; sem ela o bloqueio não funciona
                val roleActive = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    getSystemService(android.app.role.RoleManager::class.java)
                        .isRoleHeld(android.app.role.RoleManager.ROLE_CALL_SCREENING)
                } else false

                if (!roleActive) {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("⚠️ Proteção de Ligações não está ativa")
                        .setMessage(
                            "Para que o bloqueio de telemarketing funcione, você precisa primeiro ativar a " +
                            "\"Proteção de Ligações\" tocando no botão ATIVAR acima.\n\n" +
                            "O bloqueio só funciona quando o M&A Guardian é o app de triagem de chamadas padrão."
                        )
                        .setPositiveButton("Ativar agora") { _, _ -> setupCallScanner() }
                        .setNegativeButton("Entendi", null)
                        .show()
                } else {
                    Toast.makeText(this, "🚫 Telemarketing e cobrança serão bloqueados automaticamente", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "Bloqueio de telemarketing desativado", Toast.LENGTH_SHORT).show()
            }
        }

        // Botão: Denunciar / Bloquear número manualmente
        val btnReportNumber = findViewById<Button>(R.id.btnReportNumber)
        btnReportNumber.setOnClickListener {
            if (!PrefsHelper.hasFullAccess(this)) {
                Toast.makeText(
                    this,
                    "🔒 Denúncia de números é exclusiva para assinantes M&A Guardian Premium",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            showReportNumberDialog()
        }

        refreshCacheInfo()
    }

    private fun showReportNumberDialog() {
        val input = android.widget.EditText(this).apply {
            hint = "Ex: 45999123456 ou +5545999123456"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setPadding(48, 32, 48, 32)
        }

        // Tenta colar da área de transferência automaticamente
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        val clip = clipboard?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
        if (clip.replace("[^0-9+]".toRegex(), "").length >= 8) {
            input.setText(clip.trim())
            input.setSelection(input.text.length)
        }

        val blockedCount = PrefsHelper.getBlockedNumbers(this).size
        val blockedButtonText = if (blockedCount > 0) "Bloqueados ($blockedCount)" else "Bloqueados"

        android.app.AlertDialog.Builder(this)
            .setTitle("📋 Denunciar Número")
            .setMessage("O número será bloqueado localmente e reportado para a lista comunitária, protegendo todos os usuários do M&A Guardian.")
            .setView(input)
            .setPositiveButton("Bloquear e Reportar") { _, _ ->
                val raw = input.text.toString().trim()
                val normalized = PrefsHelper.normalizeForBlock(raw)
                if (normalized.length < 8) {
                    Toast.makeText(this, "⚠️ Número inválido — mínimo 8 dígitos", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (PrefsHelper.isNumberBlocked(this, raw)) {
                    Toast.makeText(this, "ℹ️ Número $normalized já está bloqueado", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                PrefsHelper.blockNumber(this, raw)
                com.maguardian.security.util.CommunityBlocksApi.reportBlock(raw)
                Toast.makeText(
                    this,
                    "✅ Número $normalized bloqueado e reportado para a comunidade!",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNeutralButton(blockedButtonText) { _, _ ->
                showBlockedNumbersDialog()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showBlockedNumbersDialog() {
        val manualBlocked = PrefsHelper.getBlockedNumbers(this).sorted()
        val communityBlocked = PrefsHelper.getCommunityBlocks(this).sorted()
        val allSearchable = (manualBlocked + communityBlocked).distinct().sorted()
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()

        val dialogBuilder = android.app.AlertDialog.Builder(this)
            .setTitle("Números bloqueados")
            .setNegativeButton("Fechar", null)
        val dialogCtx = dialogBuilder.context

        val container = android.widget.LinearLayout(dialogCtx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        val searchInput = android.widget.EditText(dialogCtx).apply {
            hint = "Digite o número para procurar ou liberar"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            isSingleLine = true
        }

        val statusView = TextView(dialogCtx).apply {
            textSize = 13f
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
        }

        val rowsContainer = android.widget.LinearLayout(dialogCtx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }

        val scrollView = android.widget.ScrollView(dialogCtx).apply {
            addView(
                rowsContainer,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (260 * density).toInt()
            )
        }

        var activeDialog: android.app.AlertDialog? = null

        fun addClickableRow(label: String, onClick: () -> Unit, addDivider: Boolean) {
            val row = TextView(dialogCtx).apply {
                text = label
                textSize = 16f
                minHeight = (48 * density).toInt()
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            rowsContainer.addView(
                row,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            if (addDivider) {
                val divider = View(dialogCtx).apply {
                    setBackgroundColor(0x33888888)
                }
                rowsContainer.addView(
                    divider,
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        (1 * density).toInt().coerceAtLeast(1)
                    )
                )
            }
        }

        fun renderRows(numbers: List<String>) {
            rowsContainer.removeAllViews()
            numbers.forEachIndexed { index, num ->
                addClickableRow(
                    label = num,
                    onClick = {
                        activeDialog?.dismiss()
                        android.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle("Desbloquear número")
                            .setMessage("Deseja desbloquear $num para voltar a receber ligações deste número?")
                            .setPositiveButton("Desbloquear") { _, _ ->
                                PrefsHelper.allowNumber(this@MainActivity, num)
                                Toast.makeText(this@MainActivity, "✅ Número $num desbloqueado", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("Cancelar", null)
                            .show()
                    },
                    addDivider = index < numbers.lastIndex
                )
            }
        }

        fun updateFilter(query: String) {
            val digits = query.filter { it.isDigit() }
            val normalizedQuery = PrefsHelper.normalizeForBlock(query)
            if (digits.isEmpty()) {
                val initialList = if (manualBlocked.isNotEmpty()) manualBlocked else allSearchable
                renderRows(initialList)
                statusView.text = when {
                    manualBlocked.isNotEmpty() ->
                        "Toque em um número para desbloquear (${manualBlocked.size})"
                    allSearchable.isNotEmpty() ->
                        "Digite o número para verificar ou desbloquear (${allSearchable.size})"
                    else ->
                        "Nenhum número bloqueado manualmente no momento. Digite um número acima para liberar."
                }
            } else {
                val matches = allSearchable.filter { num ->
                    num.contains(digits) || (normalizedQuery.isNotEmpty() && num.contains(normalizedQuery))
                }
                renderRows(matches)
                if (matches.isEmpty()) {
                    if (normalizedQuery.length >= 8) {
                        if (PrefsHelper.isNumberAllowed(this@MainActivity, normalizedQuery)) {
                            statusView.text = "✅ Número $normalizedQuery já está liberado para receber ligações."
                        } else {
                            statusView.text = "Número não encontrado na lista de bloqueados."
                            addClickableRow(
                                label = "Liberar $normalizedQuery para receber ligações",
                                onClick = {
                                    activeDialog?.dismiss()
                                    PrefsHelper.allowNumber(this@MainActivity, normalizedQuery)
                                    Toast.makeText(
                                        this@MainActivity,
                                        "✅ Número $normalizedQuery liberado para receber ligações",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                addDivider = false
                            )
                        }
                    } else {
                        statusView.text = "Número não encontrado na lista de bloqueados."
                    }
                } else {
                    statusView.text = when {
                        digits in matches || (normalizedQuery.isNotEmpty() && normalizedQuery in matches) ->
                            "Número bloqueado — toque abaixo para desbloquear"
                        else -> "${matches.size} número(s) encontrado(s) — toque para desbloquear"
                    }
                }
            }
        }

        updateFilter("")
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                updateFilter(s?.toString() ?: "")
            }
        })

        container.addView(searchInput)
        container.addView(statusView)
        container.addView(scrollView)

        activeDialog = dialogBuilder.setView(container).show()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun calculateTotalCache(): Long {
        return try {
            val statsManager = getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            val myUser = android.os.Process.myUserHandle()
            var total = 0L
            for (app in packageManager.getInstalledApplications(PackageManager.GET_META_DATA)) {
                try {
                    total += statsManager.queryStatsForPackage(
                        StorageManager.UUID_DEFAULT, app.packageName, myUser
                    ).cacheBytes
                } catch (e: Exception) { /* app sem permissão de stats, ignora */ }
            }
            total
        } catch (e: Exception) { 0L }
    }

    private val browserPackages = listOf(
        "com.android.chrome",
        "com.sec.android.app.sbrowser",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.brave.browser",
        "com.UCMobile.intl",
        "com.uc.browser.en",
        "mobi.mgeek.TunnyBrowser",
        "com.kiwibrowser.browser",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "com.yandex.browser"
    )

    @RequiresApi(Build.VERSION_CODES.O)
    private fun queryPackageCache(pkg: String): Long {
        return try {
            val statsManager = getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            statsManager.queryStatsForPackage(
                StorageManager.UUID_DEFAULT, pkg, android.os.Process.myUserHandle()
            ).cacheBytes
        } catch (e: Exception) { 0L }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun calculateBrowserCache(): Long {
        var total = 0L
        for (pkg in browserPackages) {
            try {
                packageManager.getPackageInfo(pkg, 0)
                total += queryPackageCache(pkg)
            } catch (e: Exception) { /* navegador não instalado */ }
        }
        return total
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return if (mb < 1) "${bytes / 1024} KB" else "$mb MB"
    }

    private fun refreshCacheInfo() {
        val tvCacheSize = findViewById<TextView>(R.id.tvCacheSize)
        Thread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val total = calculateTotalCache()
                val browser = calculateBrowserCache()
                runOnUiThread {
                    tvCacheSize.text = when {
                        total == 0L  -> "Toque para limpar o cache"
                        browser > 0L -> "${formatBytes(total)} em cache • Navegadores: ${formatBytes(browser)}"
                        else         -> "${formatBytes(total)} em cache"
                    }
                }
            } else {
                runOnUiThread { tvCacheSize.text = "Toque para limpar o cache" }
            }
        }.start()
    }

    private fun runCacheClean() {
        val btnCleanCache = findViewById<Button>(R.id.btnCleanCache)
        val tvCacheSize = findViewById<TextView>(R.id.tvCacheSize)
        btnCleanCache.isEnabled = false
        btnCleanCache.text = "Limpando..."
        tvCacheSize.text = "Aguarde..."

        Thread {
            // 1. Total antes da limpeza
            val totalBefore = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) calculateTotalCache() else 0L

            // 2. Limpa cache interno do app
            var ownFreed = cacheDir.walkTopDown().sumOf { it.length() }
            cacheDir.deleteRecursively()
            cacheDir.mkdirs()

            // 3. Limpa cache externo do app (cartão SD / armazenamento externo)
            externalCacheDir?.let { ext ->
                ownFreed += ext.walkTopDown().sumOf { it.length() }
                ext.deleteRecursively()
                ext.mkdirs()
            }

            // 4. Limpa cache de código compilado (API 21+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                codeCacheDir?.let { code ->
                    ownFreed += code.walkTopDown().sumOf { it.length() }
                    code.deleteRecursively()
                    code.mkdirs()
                }
            }

            // 5. Limpa arquivos temporários em filesDir
            File(filesDir, "tmp").takeIf { it.exists() }?.let { tmp ->
                ownFreed += tmp.walkTopDown().sumOf { it.length() }
                tmp.deleteRecursively()
            }

            // 6. Limpa cache WebView (cookies + armazenamento web) — na UI thread
            runOnUiThread {
                try {
                    WebStorage.getInstance().deleteAllData()
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                } catch (e: Exception) { /* WebView não disponível */ }
            }

            Thread.sleep(300)

            // 7. Mede total após limpeza
            val totalAfter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) calculateTotalCache() else 0L
            val browserAfter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) calculateBrowserCache() else 0L
            val totalFreed = if (totalBefore > totalAfter) totalBefore - totalAfter else ownFreed

            runOnUiThread {
                // A limpeza roda em segundo plano; se a tela foi fechada nesse meio-tempo,
                // mostrar o diálogo de resultado derrubava o app.
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnCleanCache.isEnabled = true
                btnCleanCache.text = "Limpar Cache"
                tvCacheSize.text = when {
                    totalAfter == 0L  -> "Toque para limpar o cache"
                    browserAfter > 0L -> "${formatBytes(totalAfter)} em cache • Navegadores: ${formatBytes(browserAfter)}"
                    else              -> "${formatBytes(totalAfter)} em cache"
                }

                val freedMsg = if (totalFreed > 0) "✓ ${formatBytes(totalFreed)} liberados!" else "Cache já estava limpo."

                if (totalAfter > 1024 * 1024) {
                    val extraInfo = if (browserAfter > 0L) " (navegadores: ${formatBytes(browserAfter)})" else ""
                    val dialogMsg = "$freedMsg\n\nAinda há ${formatBytes(totalAfter)} em cache de outros apps$extraInfo."

                    val builder = android.app.AlertDialog.Builder(this)
                        .setTitle("✓ Limpeza Concluída")
                        .setMessage(dialogMsg)
                        .setNegativeButton("Fechar", null)

                    // Android 9+: limpa cache de TODOS os apps via diálogo do sistema (1 clique)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        builder.setPositiveButton("Limpar Tudo Agora") { _, _ ->
                            openSystemScreen(
                                Intent(StorageManager.ACTION_CLEAR_APP_CACHE),
                                Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
                                Intent(android.provider.Settings.ACTION_SETTINGS)
                            )
                        }
                    } else {
                        builder.setPositiveButton("Abrir Configurações") { _, _ ->
                            openSystemScreen(
                                Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
                                Intent(android.provider.Settings.ACTION_SETTINGS)
                            )
                        }
                    }
                    builder.show()
                } else {
                    Toast.makeText(this, freedMsg, Toast.LENGTH_LONG).show()
                }
                refreshCacheInfo()
            }
        }.start()
    }

    /**
     * Pede READ_PHONE_STATE (necessário para o CallMonitorService funcionar em
     * todas as versões Android) e depois ativa o CallScreeningService no Android 10+.
     */
    private fun requestPhonePermissionAndSetup() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_PHONE_STATE)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.READ_PHONE_STATE),
                REQ_PHONE_STATE
            )
        } else {
            onPhonePermissionGranted()
        }
    }

    private fun onPhonePermissionGranted() {
        // Solicita permissão de overlay (necessária para o alerta aparecer sobre a tela de chamada)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
            !android.provider.Settings.canDrawOverlays(this)
        ) {
            android.app.AlertDialog.Builder(this)
                .setTitle("🛡️ Exibir alerta sobre ligações")
                .setMessage(
                    "Para mostrar automaticamente se a ligação é segura ou suspeita " +
                    "ENQUANTO o telefone está tocando, o M&A Guardian precisa da permissão " +
                    "\"Exibir sobre outros apps\".\n\n" +
                    "Sem ela, a análise fica apenas na barra de notificações."
                )
                .setPositiveButton("Conceder permissão") { _, _ ->
                    // Alguns aparelhos (ex.: Android Go) não têm esta tela: abrir direto
                    // derrubava o app. Cai para os detalhes do app nas Configurações.
                    openSystemScreen(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        ),
                        appDetailsSettingsIntent()
                    )
                }
                .setNegativeButton("Agora não", null)
                .show()
        }
        // Android 14+: USE_FULL_SCREEN_INTENT requer concessão manual pelo usuário
        // (não é mais auto-concedida para apps que não são de chamada/alarme)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            @Suppress("NewApi")
            if (!nm.canUseFullScreenIntent()) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("⚡ Alerta sobre tela de chamada")
                    .setMessage(
                        "No Android 14+, o M&A Guardian precisa de uma permissão extra para " +
                        "mostrar o alerta DE ANÁLISE DIRETAMENTE sobre a tela de chamada.\n\n" +
                        "Toque em \"Ativar\" e ligue a opção \"Exibir como tela cheia\" para o M&A Guardian."
                    )
                    .setPositiveButton("Ativar") { _, _ ->
                        openSystemScreen(
                            android.content.Intent(
                                @Suppress("NewApi")
                                android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                android.net.Uri.parse("package:$packageName")
                            ),
                            appDetailsSettingsIntent()
                        )
                    }
                    .setNegativeButton("Agora não", null)
                    .show()
            }
        }
        // Inicia o serviço universal de monitoramento de ligações
        com.maguardian.security.service.CallMonitorService.start(this)
        // No Android 10+ também ativa a role oficial de triagem
        setupCallScanner()
    }

    /**
     * Solicita a role ROLE_CALL_SCREENING (Android 10+) para ativar triagem de ligações.
     * API oficial do Android — sem permissões perigosas, aprovada pela Play Store.
     */
    private fun setupCallScanner() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(android.app.role.RoleManager::class.java)
            if (roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_SCREENING)) {
                // Já ativo — perguntar se quer desativar
                android.app.AlertDialog.Builder(this)
                    .setTitle("📞 Proteção de Ligações")
                    .setMessage("A proteção de ligações está ativa.\n\nPara desativar, acesse as configurações do sistema e remova o M&A Guardian como app de triagem de chamadas.")
                    .setPositiveButton("Abrir Configurações") { _, _ ->
                        openSystemScreen(
                            Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                            Intent(android.provider.Settings.ACTION_SETTINGS)
                        )
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            } else if (roleManager.isRoleAvailable(android.app.role.RoleManager.ROLE_CALL_SCREENING)) {
                val intent = roleManager.createRequestRoleIntent(android.app.role.RoleManager.ROLE_CALL_SCREENING)
                startActivityForResult(intent, 9001)
            } else {
                showCallScannerFallbackDialog()
            }
        } else {
            showCallScannerFallbackDialog()
        }
    }

    private fun updateBlockTelemarketingStatus(tv: TextView, enabled: Boolean) {
        if (enabled) {
            tv.text = "Ativado — telemarketing e cobrança bloqueados automaticamente"
            tv.setTextColor(GuardianAppearance.color(this, R.color.guardian_success))
        } else {
            tv.text = "Desativado — ligações de cobrança passam normalmente"
            tv.setTextColor(GuardianAppearance.color(this, R.color.guardian_muted))
        }
    }

    private fun updateCallScannerButton() {
        val btn = findViewById<Button>(R.id.btnCallScanner) ?: return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(android.app.role.RoleManager::class.java)
            val isActive = roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_SCREENING)
            if (isActive) {
                btn.text = "Proteção de ligações\nDesativar"
                btn.setTextColor(GuardianAppearance.color(this, R.color.guardian_ink))
                btn.background = ContextCompat.getDrawable(this, R.drawable.guardian_secondary)
            } else {
                btn.text = "Proteção de ligações\nAtivar"
                btn.setTextColor(GuardianAppearance.color(this, R.color.guardian_ink))
                btn.background = ContextCompat.getDrawable(this, R.drawable.guardian_secondary)
            }
        }
    }

    /**
     * Abre a primeira tela do sistema disponível. Nem todo aparelho tem todas as telas
     * de Configurações; um startActivity direto lançava ActivityNotFoundException e
     * fechava o app.
     */
    private fun openSystemScreen(vararg intents: Intent) {
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Tela do sistema indisponível: ${intent.action}", e)
            }
        }
        Toast.makeText(this, "Não foi possível abrir esta tela do Android neste aparelho.", Toast.LENGTH_LONG).show()
    }

    private fun appDetailsSettingsIntent() = Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null)
    )

    private fun showCallScannerFallbackDialog() {
        android.app.AlertDialog.Builder(this)
            .setTitle("📞 Proteção de Ligações")
            .setMessage(
                "Este recurso requer Android 10 ou superior.\n\n" +
                "Para ativar manualmente:\n" +
                "Configurações → Apps → App de telefone padrão → Identificador de chamadas e spam → M&A Guardian"
            )
            .setPositiveButton("Abrir Configurações") { _, _ ->
                openSystemScreen(
                    Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                    Intent(android.provider.Settings.ACTION_SETTINGS)
                )
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /**
     * Mostra diálogo com lista de apps ordenados por tamanho de cache (maior primeiro).
     * Cada item tem botão "Abrir" que abre as configurações do app para limpeza manual.
     */
    private fun showAppCacheDialog() {
        startActivity(Intent(this, AppCacheActivity::class.java))
    }

    /**
     * Chamado em onResume(): inicia serviço + scan automático se permissões foram
     * recém-concedidas, sem exibir nenhum diálogo. Cobre o caso em que o usuário
     * saiu para Configurações, concedeu UsageStats e voltou ao app.
     */
    private fun maybeStartServiceSilently() {
        if (!PrefsHelper.hasFullAccess(this)) return
        val status = PermissionHelper.checkAll(this)
        if (!status.allGranted) return
        if (PrefsHelper.isProtectionEnabled(this)) startDetectionService()
        if (PrefsHelper.getLastScan(this) == 0L && !isScanning) {
            runManualScan()
        }
    }

    private fun checkPermissionsAndStart() {
        if (!PrefsHelper.hasFullAccess(this)) return
        val status = PermissionHelper.checkAll(this)
        if (status.allGranted) {
            if (PrefsHelper.isProtectionEnabled(this)) startDetectionService()
            if (PrefsHelper.getLastScan(this) == 0L && !isScanning) {
                runManualScan()
            }
        } else {
            showPermissionsDialog()
        }
    }

    private fun toggleProtection() {
        val enabled = PrefsHelper.isProtectionEnabled(this)
        PrefsHelper.setProtectionEnabled(this, !enabled)
        if (!enabled) {
            if (PermissionHelper.checkAll(this).allGranted) {
                startDetectionService()
            } else {
                showPermissionsDialog()
            }
        } else {
            stopService(Intent(this, PopupDetectorService::class.java))
        }
        refreshUI()
    }

    private fun startDetectionService() {
        val intent = Intent(this, PopupDetectorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Log.i(TAG, "Serviço de detecção iniciado")
    }

    private var isScanning = false

    // ── Varredura animada para não-assinantes (10 segundos) ──────────────────

    private fun runFreeUserScan() {
        if (isScanning) return
        isScanning = true

        val btnScan = findViewById<Button>(R.id.btnScan)
        btnScan.isEnabled = false
        btnScan.text = "Escaneando..."

        val dialogView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(60, 48, 60, 32)
        }
        val tvStep = android.widget.TextView(this).apply {
            text = "Consultando aplicativos instalados..."
            textSize = 13f
            setTextColor(GuardianAppearance.color(this@MainActivity, R.color.guardian_muted))
            gravity = android.view.Gravity.CENTER
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 24 }
        }
        val progressBar = android.widget.ProgressBar(
            this, null, android.R.style.Widget_ProgressBar_Horizontal
        ).apply {
            max = 100
            progress = 0
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        dialogView.addView(tvStep)
        dialogView.addView(progressBar)

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Analisando aplicativos")
            .setView(dialogView)
            .setCancelable(false)
            .show()

        fun finishDialog() {
            dialog.dismiss()
            isScanning = false
            btnScan.isEnabled = true
            btnScan.text = "Analisar apps instalados"
            refreshUI()
        }

        val report = ManualScanReport()
        val reassessedWithoutAlert = mutableSetOf<String>()
        Thread {
            try {
                ensureThreatChannelExists()
                val pkgs = packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS)
                val launcherPkgs = packageManager
                    .queryIntentActivities(
                        Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }, 0
                    ).map { it.activityInfo.packageName }.toSet()

                for ((index, pkg) in pkgs.withIndex()) {
                    if (index % 10 == 0) runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            progressBar.progress = index * 100 / pkgs.size.coerceAtLeast(1)
                            tvStep.text = "Verificando apps: ${index + 1} de ${pkgs.size}"
                        }
                    }
                    val pkgName = pkg.packageName
                    if (pkgName == packageName) continue
                    if (PrefsHelper.isThreatKept(this, pkgName)) continue
                    if (MalwareDatabase.isSystemPrefix(pkgName)) continue
                    if (MalwareDatabase.isTrustedApp(pkgName)) continue
                    if (MalwareDatabase.isScanExempt(pkgName)) continue

                    val appInfo = pkg.applicationInfo ?: continue
                    val appLabel = try {
                        packageManager.getApplicationLabel(appInfo).toString()
                    } catch (e: Exception) { pkgName }

                    val isSystemApp = (appInfo.flags and
                        (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                         android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                    val hasLauncher = pkgName in launcherPkgs

                    // One installed package, at most one alert. Keep all existing
                    // database, hidden-app and heuristic checks in priority order.
                    val finding = MalwareDatabase.isMalware(pkgName, this)
                        ?: MalwareDatabase.checkHiddenApp(
                            pkgName, appLabel, pkg.requestedPermissions, hasLauncher, isSystemApp
                        )
                        ?: MalwareDatabase.checkHeuristic(pkgName, appLabel, pkg.requestedPermissions)
                    if (finding != null) {
                        PrefsHelper.saveThreat(this, finding)
                        report.record(ManualScanReport.Finding(pkgName, appLabel, finding.description))
                    } else {
                        reassessedWithoutAlert.add(pkgName)
                        MalwareDatabase.checkAdwarePermissions(
                            pkgName, appLabel, pkg.requestedPermissions, isSystemApp
                        )?.let {
                            // Declared capabilities are information for review,
                            // not proof of malicious activity or an active threat.
                            report.record(ManualScanReport.Finding(
                                pkgName, appLabel, it.description, permissionOnly = true
                            ))
                        }
                    }
                }
                PrefsHelper.archivePermissionOnlyFindings(this, reassessedWithoutAlert)
                PrefsHelper.setLastScan(this, System.currentTimeMillis())
                PrefsHelper.incrementScanCount(this)
                // Completion depends on the real scan, not a ten-second timer.
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        finishDialog()
                        showFreeScanResult(report)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro na varredura silenciosa (não-assinante)", e)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        finishDialog()
                        android.app.AlertDialog.Builder(this)
                            .setTitle("Análise não concluída")
                            .setMessage("Não foi possível concluir a verificação. Tente novamente. " +
                                "Uma análise incompleta não confirma que o aparelho está seguro.")
                            .setPositiveButton("Entendi", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    private fun showFreeScanResult(report: ManualScanReport) {
        val summary = if (report.alertCount > 0) {
            "${report.alertCount} app(s) sinalizado(s) para revisão nesta análise.\n\n" +
                "Indícios não confirmam, por si só, que um aplicativo está infectado."
        } else {
            "Nenhuma ameaça identificada nesta verificação."
        }
        val result = android.app.AlertDialog.Builder(this)
            .setTitle("Análise concluída")
            .setMessage(summary)
            .setNegativeButton("Fechar", null)
        if (!PrefsHelper.isSubscriptionActive(this)) {
            result.setPositiveButton("Seja Premium") { _, _ ->
                subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
            }
        }
        result.show()
    }

    // ─────────────────────────────────────────────────────────────────────────

    private fun runManualScan() {
        if (!PrefsHelper.hasFullAccess(this)) {
            runFreeUserScan()
            return
        }

        if (isScanning) return
        isScanning = true

        val btnScan = findViewById<Button>(R.id.btnScan)
        btnScan.isEnabled = false
        btnScan.text = "Escaneando..."

        Thread {
            val installedPackages = try {
                packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao listar pacotes", e)
                runOnUiThread {
                    isScanning = false
                    btnScan.isEnabled = true
                    btnScan.text = "Analisar apps instalados"
                }
                return@Thread
            }

            ensureThreatChannelExists()

            // Pré-computa conjunto de packages com ícone no launcher (uma só query — rápido)
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val packagesWithLauncher = packageManager
                .queryIntentActivities(launcherIntent, 0)
                .map { it.activityInfo.packageName }
                .toSet()

            var threatsFound = 0

            for (pkg in installedPackages) {
                val pkgName = pkg.packageName

                // Pula o próprio app, apps de sistema, vendors confiáveis e isentos de varredura
                if (pkgName == packageName) continue
                if (PrefsHelper.isThreatKept(this, pkgName)) continue
                if (MalwareDatabase.isSystemPrefix(pkgName)) continue
                if (MalwareDatabase.isTrustedApp(pkgName)) continue
                if (MalwareDatabase.isScanExempt(pkgName)) continue

                val appInfo = pkg.applicationInfo ?: continue
                val appLabel = try {
                    packageManager.getApplicationLabel(appInfo).toString()
                } catch (e: Exception) { pkgName }

                val isSystemApp = (appInfo.flags and
                    (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                     android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                val hasLauncherIcon = pkgName in packagesWithLauncher

                // 1. Banco de dados de malware conhecido (detecção exata)
                val malware = MalwareDatabase.isMalware(pkgName, this)
                if (malware != null) {
                    PrefsHelper.saveThreat(this, malware)
                    sendScanThreatNotification(malware)
                    threatsFound++
                    Log.w(TAG, "Ameaça (banco): $pkgName")
                    continue
                }

                // 2. Detecção de apps ocultos: sem ícone, nome invisível ou fake sistema
                val hidden = MalwareDatabase.checkHiddenApp(
                    pkgName, appLabel, pkg.requestedPermissions, hasLauncherIcon, isSystemApp
                )
                if (hidden != null) {
                    PrefsHelper.saveThreat(this, hidden)
                    sendScanThreatNotification(hidden)
                    threatsFound++
                    Log.w(TAG, "Ameaça (oculto): $pkgName — ${hidden.description}")
                    continue
                }

                // 3. Heurística: nome suspeito + permissões perigosas
                val heuristic = MalwareDatabase.checkHeuristic(
                    pkgName, appLabel, pkg.requestedPermissions
                )
                if (heuristic != null) {
                    PrefsHelper.saveThreat(this, heuristic)
                    sendScanThreatNotification(heuristic)
                    threatsFound++
                    Log.w(TAG, "Ameaça (heurística): $pkgName — ${heuristic.description}")
                }
            }

            PrefsHelper.setLastScan(this, System.currentTimeMillis())
            PrefsHelper.incrementScanCount(this)

            runOnUiThread {
                isScanning = false
                btnScan.isEnabled = true
                btnScan.text = "Analisar apps instalados"
                refreshUI()
                val msg = when {
                    threatsFound > 0 -> "⚠️ $threatsFound ameaça(s) encontrada(s)! Veja abaixo."
                    else -> "✓ Dispositivo limpo! Nenhuma ameaça detectada."
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /**
     * Garante que o canal de notificações de ameaças existe antes de enviar qualquer
     * notificação da varredura manual — necessário se o serviço ainda não foi iniciado.
     */
    private fun ensureThreatChannelExists() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(PopupDetectorService.CHANNEL_ID_THREAT) == null) {
            NotificationChannel(
                PopupDetectorService.CHANNEL_ID_THREAT,
                "Ameaças Detectadas",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Alertas de apps maliciosos instalados no dispositivo"
                enableVibration(true)
                nm.createNotificationChannel(this)
            }
        }
    }

    /**
     * Envia notificação individual para cada ameaça encontrada na varredura.
     * Chamado em background thread — NotificationManager é thread-safe.
     */
    private fun sendScanThreatNotification(malware: MalwareDatabase.MalwareEntry) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val isSubscribed = PrefsHelper.hasFullAccess(this)

        val severity = when (malware.severity) {
            "high" -> "ALTA"
            "medium" -> "MÉDIA"
            else -> "BAIXA"
        }

        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = if (isSubscribed) {
            val uninstallIntent = Intent(Intent.ACTION_DELETE).apply {
                data = Uri.parse("package:${malware.packageName}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val uninstallPi = PendingIntent.getActivity(
                this, malware.packageName.hashCode(), uninstallIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            NotificationCompat.Builder(this, PopupDetectorService.CHANNEL_ID_THREAT)
                .setSmallIcon(R.drawable.ic_shield_alert)
                .setContentTitle("⚠️ Ameaça Detectada — Severidade $severity")
                .setContentText("${malware.appName} está instalado no dispositivo")
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText("${malware.appName} (${malware.packageName})\n${malware.description}")
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .addAction(R.drawable.ic_delete, "Desinstalar", uninstallPi)
                .setColor(0xFFDC2626.toInt())
                .build()
        } else {
            // Não-assinante: genérico, sem nome do app e sem botão de desinstalar
            val subPi = PendingIntent.getActivity(
                this, 1,
                Intent(this, SubscriptionActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            NotificationCompat.Builder(this, PopupDetectorService.CHANNEL_ID_THREAT)
                .setSmallIcon(R.drawable.ic_shield_alert)
                .setContentTitle("⚠️ Risco Detectado no Dispositivo")
                .setContentText("Um app suspeito foi encontrado. Ative o Premium para ver detalhes e remover.")
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText("Seu dispositivo pode estar em risco.\n\nAtive a proteção Premium para identificar e remover a ameaça imediatamente.")
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(subPi)
                .addAction(R.drawable.ic_shield_alert, "🎁 7 Dias Grátis", subPi)
                .setColor(0xFFDC2626.toInt())
                .build()
        }

        nm.notify(malware.packageName.hashCode(), notification)
    }

    private fun refreshUI() {
        GuardianNotices.refresh(this)
        val title = android.text.SpannableString(
            if (PrefsHelper.isSubscriptionActive(this)) "M&A Guardian PRO" else "M&A Guardian"
        )
        if (PrefsHelper.isSubscriptionActive(this)) {
            title.setSpan(android.text.style.ForegroundColorSpan(0xFF2196F3.toInt()),
                13, title.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            title.setSpan(android.text.style.RelativeSizeSpan(0.7f),
                13, title.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        findViewById<TextView>(R.id.tvAppTitle).text = title
        val permStatus = PermissionHelper.checkAll(this)
        val protectionEnabled = PrefsHelper.isProtectionEnabled(this)
        val totalScans = PrefsHelper.getScanCount(this)
        val lastScanMs = PrefsHelper.getLastScan(this)
        val threats = PrefsHelper.getThreats(this)

        // Reconcile removals before rendering every count from the same active list.
        val activeThreats = (0 until threats.length())
            .map { threats.getJSONObject(it) }
            .filter { it.optString("status", "detected") == "detected" }
            .filter { threat ->
                val pkg = threat.getString("packageName")
                val installed = try { packageManager.getPackageInfo(pkg, 0); true }
                                catch (e: Exception) { false }
                if (!installed) PrefsHelper.markThreatRemoved(this, pkg)
                installed
            }
        val totalFound = activeThreats.size
        removedCountHandler.removeCallbacks(removedCountReset)
        val removedCountDelay = PrefsHelper.getRemovedCountResetDelay(this)
        val totalRemoved = PrefsHelper.getTotalThreatsRemoved(this)
        if (screenResumed && removedCountDelay > 0L) {
            removedCountHandler.postDelayed(removedCountReset, removedCountDelay)
        }

        val tvStatus = findViewById<TextView>(R.id.tvStatus)
        val tvStatusBadge = findViewById<TextView>(R.id.tvStatusBadge)
        val tvStatusDesc = findViewById<TextView>(R.id.tvStatusDesc)
        val tvSecurityRate = findViewById<TextView>(R.id.tvSecurityRate)
        val tvScansClean = findViewById<TextView>(R.id.tvScansClean)
        val tvTotalFound = findViewById<TextView>(R.id.tvTotalFound)
        val tvTotalRemoved = findViewById<TextView>(R.id.tvTotalRemoved)
        val tvTotalScans = findViewById<TextView>(R.id.tvTotalScans)
        val tvLastScan = findViewById<TextView>(R.id.tvLastScan)
        val tvThreatCount = findViewById<TextView>(R.id.tvThreatCount)
        val btnToggle = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.btnToggle)
        val llThreats = findViewById<LinearLayout>(R.id.llThreats)
        val layoutPermWarning = findViewById<LinearLayout>(R.id.layoutPermWarning)
        val tvPermWarning = findViewById<TextView>(R.id.tvPermWarning)
        val layoutNotifWarning = findViewById<LinearLayout>(R.id.layoutNotifWarning)
        val btnNotifPermission = findViewById<Button>(R.id.btnNotifPermission)
        val cardStatus = findViewById<LinearLayout>(R.id.cardStatus)
        val ivShield = findViewById<android.widget.ImageView>(R.id.ivShield)
        val layoutEmpty = findViewById<LinearLayout>(R.id.layoutEmpty)
        val layoutThreatsLocked = findViewById<LinearLayout>(R.id.layoutThreatsLocked)
        val tvThreatsLockedCount = findViewById<TextView>(R.id.tvThreatsLockedCount)
        val btnUnlockThreats = findViewById<Button>(R.id.btnUnlockThreats)

        // Aviso de permissões de uso
        if (!permStatus.allGranted) {
            layoutPermWarning.visibility = View.VISIBLE
            tvPermWarning.text = "Permissão necessária: Acesso ao Histórico de Uso de Apps"
            startPulse(R.id.layoutPermWarning)
        } else {
            layoutPermWarning.visibility = View.GONE
            stopPulse(R.id.layoutPermWarning)
        }

        // Card de notificações — aparece sempre que a permissão não foi concedida (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (notifGranted) {
                layoutNotifWarning.visibility = View.GONE
                stopPulse(R.id.layoutNotifWarning)
            } else {
                layoutNotifWarning.visibility = View.VISIBLE
                startPulse(R.id.layoutNotifWarning)
                btnNotifPermission.setOnClickListener {
                    // Tenta pedir a permissão; se já negada antes, o Android redireciona
                    // automaticamente para as configurações do app.
                    // shouldShowRequestPermissionRationale também é false quando a permissão
                    // NUNCA foi pedida (ex.: usuário tocou "Agora não" no aviso inicial);
                    // nesse caso o botão levava às Configurações em vez de mostrar o pedido.
                    if (shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) ||
                        !PrefsHelper.hasPromptedNotifPermission(this)) {
                        PrefsHelper.setNotifPermissionPrompted(this)
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        // Usuário marcou "Não perguntar novamente" — abre Configurações do app
                        val intent = android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", packageName, null)
                        )
                        startActivity(intent)
                    }
                }
            }
        } else {
            layoutNotifWarning.visibility = View.GONE
        }

        // Taxa de segurança — não-assinantes sempre 0%
        val isSubscribed = PrefsHelper.hasFullAccess(this)
        val isProtectionActive = isSubscribed && protectionEnabled && permStatus.allGranted
        val securityPct = if (isProtectionActive) 100 else 0
        tvSecurityRate.text = "$securityPct%"
        tvSecurityRate.setTextColor(
            ContextCompat.getColor(this,
                if (securityPct == 100) R.color.success else R.color.danger)
        )
        tvScansClean.text = if (isProtectionActive) "Em tempo real" else "Desativada"

        // Presentation only; full-access, protection and permission checks stay unchanged.
        val isFullyActive = isSubscribed && protectionEnabled && permStatus.allGranted
        ivShield.imageTintList = android.content.res.ColorStateList.valueOf(
            GuardianAppearance.color(this,
                if (isFullyActive) R.color.guardian_success else R.color.guardian_danger)
        )
        if (isFullyActive) {
            cardStatus.background = ContextCompat.getDrawable(this, R.drawable.guardian_protection_card)
            tvStatus.text = "Proteção em tempo real"
            tvStatus.setTextColor(GuardianAppearance.color(this, R.color.guardian_ink))
            tvStatusBadge.text = "Ativa"
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
            tvStatusBadge.background = ContextCompat.getDrawable(this, R.drawable.badge_success)
            tvStatusDesc.text = "Monitoramento ativo"
            ivShield.setImageResource(R.drawable.guardian_outline_shield)
        } else {
            cardStatus.background = ContextCompat.getDrawable(this, R.drawable.guardian_protection_card)
            tvStatus.text = "Proteção em tempo real"
            tvStatus.setTextColor(GuardianAppearance.color(this, R.color.guardian_ink))
            tvStatusBadge.text = when {
                !isSubscribed -> "Disponível ›"
                !permStatus.allGranted -> "Permissões"
                else -> "Pausada"
            }
            tvStatusBadge.setTextColor(if (!isSubscribed) android.graphics.Color.WHITE
                else GuardianAppearance.color(this, R.color.guardian_warning))
            tvStatusBadge.background = ContextCompat.getDrawable(this,
                if (!isSubscribed) R.drawable.guardian_availability_button else R.drawable.badge_danger)
            tvStatusDesc.text = when {
                !isSubscribed -> "Ativar monitoramento"
                !permStatus.allGranted -> "Permissões pendentes"
                else -> "Ativar monitoramento"
            }
            ivShield.setImageResource(R.drawable.guardian_outline_shield)
        }
        btnToggle.isChecked = isFullyActive
        btnToggle.contentDescription = if (isFullyActive) "Desativar monitoramento"
            else if (isSubscribed && !permStatus.allGranted) "Monitoramento inativo: permissões pendentes"
            else "Ativar monitoramento"
        // Changing the badge background also changes its drawable padding.
        tvStatusBadge.setPadding((10 * resources.displayMetrics.density).toInt(),
            (8 * resources.displayMetrics.density).toInt(),
            (10 * resources.displayMetrics.density).toInt(),
            (8 * resources.displayMetrics.density).toInt())
        tvStatusBadge.visibility = View.VISIBLE
        findViewById<TextView>(R.id.tvProtectionTrial).apply {
            val offer = if (::billing.isInitialized) billing.offerPresentation() else null
            visibility = if (!PrefsHelper.isSubscriptionActive(this@MainActivity) &&
                (offer == null || offer.sevenDayTrial)) View.VISIBLE else View.GONE
            text = "Experimente 7 dias grátis"
        }

        // Daily events are independent of the legacy reset/cyclic counters.
        try {
            val daily = com.maguardian.security.data.ActivityJournal.daily(this)
            tvTotalFound.text = daily.found.toString()
            tvTotalRemoved.text = daily.removed.toString()
            tvTotalScans.text = daily.scans.toString()
            val knownLast = maxOf(daily.lastScan, lastScanMs)
            tvLastScan.text = if (knownLast > 0) SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date(knownLast)) else "—"
            findViewById<TextView>(R.id.tvJournalState).text =
                if (com.maguardian.security.data.ActivityJournal.incomplete(this)) "Alguns eventos não puderam ser registrados; os totais podem estar incompletos."
                else "Registros a partir desta atualização."
        } catch (_: Exception) {
            listOf(tvTotalFound, tvTotalRemoved, tvTotalScans, tvLastScan).forEach { it.text = "—" }
            findViewById<TextView>(R.id.tvJournalState).text = "Resumo indisponível. Não foi possível ler os registros locais."
        }

        // Active findings are distinct from today's events.
        tvThreatCount.text = "${activeThreats.size} ameaça(s) ativa(s)"
        llThreats.removeAllViews()

        if (!isSubscribed && activeThreats.isNotEmpty()) {
            // Usuário sem assinatura com ameaças: mostra card bloqueado com contagem
            layoutEmpty.visibility = View.GONE
            layoutThreatsLocked.visibility = View.VISIBLE
            llThreats.visibility = View.GONE
            val n = activeThreats.size
            tvThreatsLockedCount.text = if (n == 1)
                "⚠️ 1 ameaça detectada no seu dispositivo"
            else
                "⚠️ $n ameaças detectadas no seu dispositivo"
            btnUnlockThreats.setOnClickListener {
                subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
            }
        } else {
            // Sem assinatura e sem ameaças: estado vazio normal
            // Com assinatura: mostra lista completa
            layoutThreatsLocked.visibility = View.GONE
            llThreats.visibility = View.VISIBLE
            layoutEmpty.visibility = if (activeThreats.isEmpty()) View.VISIBLE else View.GONE
        }

        if (!isSubscribed) return  // Não renderiza a lista de ameaças para usuários grátis

        for (threat in activeThreats.take(10)) {
            val view = layoutInflater.inflate(R.layout.item_threat_preview, llThreats, false)
            view.findViewById<TextView>(R.id.tvThreatName).text = threat.getString("appName")
            view.findViewById<TextView>(R.id.tvThreatPackage).text = threat.getString("packageName")
            view.findViewById<TextView>(R.id.tvThreatType).text = when (threat.getString("threatType")) {
                "popup" -> "Pop-up Invasivo"
                "overlay" -> "Overlay de Tela"
                "notification" -> "Notificação Invasiva"
                "hidden" -> "App Oculto"
                else -> threat.getString("threatType")
            }
            view.findViewById<TextView>(R.id.tvThreatSeverity).text = when (threat.getString("severity")) {
                "critical" -> "CRÍTICO"
                "high" -> "ALTO"
                "medium" -> "MÉDIO"
                else -> "BAIXO"
            }

            val btnUninstall = view.findViewById<Button>(R.id.btnUninstall)
            val btnKeep = view.findViewById<Button>(R.id.btnKeep)
            val pkg = threat.getString("packageName")
            btnUninstall.setOnClickListener {
                requireSubscriptionToUninstall(pkg)
            }
            btnKeep.setOnClickListener {
                PrefsHelper.markThreatKept(this, pkg)
                Toast.makeText(
                    this,
                    "App mantido. Você não receberá novos alertas sobre ele.",
                    Toast.LENGTH_LONG,
                ).show()
                refreshUI()
            }

            llThreats.addView(view)
        }
    }

    // ── Animação de pulso vermelho↔amarelo para avisos ───────────────────────

    private fun startPulse(viewId: Int) {
        if (pulseAnimators.containsKey(viewId)) return
        val view = findViewById<View>(viewId) ?: return
        val animator = ValueAnimator.ofFloat(0.88f, 1f).apply {
            duration = 1200
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { va ->
                view.alpha = va.animatedValue as Float
            }
            start()
        }
        pulseAnimators[viewId] = animator
    }

    private fun stopPulse(viewId: Int) {
        pulseAnimators.remove(viewId)?.cancel()
        findViewById<View>(viewId)?.alpha = 1f
    }

    private fun stopAllPulses() {
        pulseAnimators.values.forEach { it.cancel() }
        pulseAnimators.clear()
    }

    // ── Alertas periódicos para não-assinantes ────────────────────────────────

    private fun scheduleTrialAlertsIfNeeded() {
        if (PrefsHelper.hasFullAccess(this)) return
        if (PrefsHelper.isTrialAlarmSet(this)) return

        val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // 3 horários fixos por dia: 09:00, 13:00 e 20:00
        val scheduleHours = listOf(9, 13, 20)
        val requestCodes  = listOf(8881, 8882, 8883)

        scheduleHours.forEachIndexed { i, hour ->
            val intent = Intent(this, TrialAlertReceiver::class.java).apply {
                putExtra("slot", i)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                this, requestCodes[i], intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, hour)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
                // Se o horário já passou hoje, agenda para amanhã
                if (timeInMillis <= System.currentTimeMillis()) {
                    add(java.util.Calendar.DAY_OF_YEAR, 1)
                }
            }

            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                cal.timeInMillis,
                AlarmManager.INTERVAL_DAY,
                pendingIntent
            )
            Log.i(TAG, "Alerta trial agendado: ${hour}h → ${cal.time}")
        }

        PrefsHelper.setTrialAlarmSet(this, true)
    }

    private fun maybeShowTrialPopup() {
        if (PrefsHelper.hasFullAccess(this)) return

        val now = System.currentTimeMillis()
        val lastPopup = PrefsHelper.getLastTrialPopup(this)
        val minIntervalMs = 4 * 60 * 60 * 1000L // 4 horas

        if (lastPopup != 0L && (now - lastPopup) < minIntervalMs) return

        PrefsHelper.setLastTrialPopup(this, now)

        val messages = TrialAlertReceiver.MESSAGES
        val idx = PrefsHelper.getTrialNotifCount(this) % messages.size
        val alertMsg = messages[idx]

        android.app.AlertDialog.Builder(this)
            .setMessage(
                "Ative 7 dias grátis e proteja seu celular com monitoramento em tempo real, " +
                "remoção de ameaças e detecção de adware."
            )
            .setPositiveButton("🎁 Ativar 7 Dias Grátis") { _, _ ->
                subscriptionLauncher.launch(Intent(this, SubscriptionActivity::class.java))
            }
            .setNegativeButton("Agora não", null)
            .show()
    }

    // ─────────────────────────────────────────────────────────────────────────

    private fun checkAndRequestNotifPermission() {
        // Apenas Android 13+ precisa pedir permissão de notificação em runtime
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val alreadyGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (alreadyGranted) return
        if (PrefsHelper.hasAskedNotifPermission(this)) return

        // Primeira abertura: mostrar dialog explicativo antes do prompt do sistema
        PrefsHelper.setNotifPermissionAsked(this)
        android.app.AlertDialog.Builder(this)
            .setTitle("🔔 Ativar Notificações")
            .setMessage(
                "O M&A Guardian pode te alertar imediatamente quando detectar:\n\n" +
                "• Pop-ups invasivos\n" +
                "• Adware instalado\n" +
                "• Apps suspeitos em segundo plano\n\n" +
                "Deseja receber esses alertas?"
            )
            .setPositiveButton("Sim, ativar") { _, _ ->
                PrefsHelper.setNotifPermissionPrompted(this)
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            .setNegativeButton("Agora não", null)
            .show()
    }

    private fun showPermissionsDialog() {
        val status = PermissionHelper.checkAll(this)

        if (status.usageStats) {
            Toast.makeText(this, "✓ Permissão já concedida!", Toast.LENGTH_SHORT).show()
            return
        }

        android.app.AlertDialog.Builder(this)
            .setTitle("Permissão Necessária")
            .setMessage(
                "O M&A Guardian precisa de acesso ao Histórico de Uso de Apps para " +
                "detectar pop-ups e adware em tempo real.\n\n" +
                "Na tela que abrir:\n" +
                "1. Encontre \"M&A Guardian\" na lista\n" +
                "2. Ative o acesso\n\n" +
                "Essa é a única permissão necessária para o funcionamento completo."
            )
            .setPositiveButton("Abrir Configurações") { _, _ ->
                PermissionHelper.openUsageStatsSettings(this)
            }
            .setNegativeButton("Agora não", null)
            .show()
    }
}
