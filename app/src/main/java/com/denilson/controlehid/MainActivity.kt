package com.denilson.controlehid

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.ConsumerIrManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.text.Normalizer
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    @Volatile private var dadb: Dadb? = null
    @Volatile private var isConnected = false
    @Volatile private var isConnecting = false
    @Volatile private var screenWidth = 1920
    @Volatile private var screenHeight = 1080
    @Volatile private var isResolvingService = false

    private var irManager: ConsumerIrManager? = null
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val nsdQueue = ArrayDeque<NsdServiceInfo>()

    private lateinit var statusText: TextView
    private lateinit var statusLed: View

    private var currentLedColor = "#FFC107"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val repeatHandler = Handler(Looper.getMainLooper())
    private val adbExecutor = Executors.newSingleThreadExecutor()

    private val reconnectRunnable = Runnable {
        if (!isConnected && !isConnecting && !isFinishing && !isDestroyed) {
            connectAdb(silent = true)
        }
    }

    private val nsdTimeoutRunnable = Runnable {
        if (discoveryListener != null) {
            stopNsdDiscovery()
            activeSearchStatusLabel?.let { label ->
                if (label.text.toString().startsWith("Procurando")) {
                    label.text = "Nenhum ADB encontrado automaticamente"
                }
            }
        }
    }
    private var activeSearchStatusLabel: TextView? = null

    private val prefsName = "controle_wifi_prefs"
    private val keyIp = "projector_ip"
    private val keyPort = "projector_port"
    private val keyPkgPrefix = "pkg_"
    private val defaultIp = ""
    private val defaultPort = 5555

    // Código infravermelho NEC exato para o projetor Magcubic HY320 (Address 0xFF00, Command 0x14)
    private val irPowerFreq = 38000
    private val irPowerPattern = intArrayOf(
        // Cabeçalho NEC (9000us pulso + 4500us pausa)
        9000, 4500,
        // Address Low: 0x00 (00000000)
        560, 560, 560, 560, 560, 560, 560, 560, 560, 560, 560, 560, 560, 560, 560, 560,
        // Address High: 0xFF (11111111)
        560, 1690, 560, 1690, 560, 1690, 560, 1690, 560, 1690, 560, 1690, 560, 1690, 560, 1690,
        // Command: 0x14 (LSB first: 0, 0, 1, 0, 1, 0, 0, 0)
        560, 560, 560, 560, 560, 1690, 560, 560, 560, 1690, 560, 560, 560, 560, 560, 560,
        // ~Command: 0xEB (LSB first: 1, 1, 0, 1, 0, 1, 1, 1)
        560, 1690, 560, 1690, 560, 560, 560, 1690, 560, 560, 560, 1690, 560, 1690, 560, 1690,
        // Pulso final de parada
        560
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setupUi()
            initIr()
            nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
            connectAdb()
        } catch (e: Throwable) {
            val tv = TextView(this).apply {
                text = "ERRO AO ABRIR:\n${e.javaClass.simpleName}: ${e.message}"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.BLACK)
                setPadding(40, 120, 40, 40)
                textSize = 15f
            }
            setContentView(tv)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isConnected && !isConnecting && getSavedIp().isNotBlank()) {
            connectAdb(silent = true)
        }
    }

    override fun onPause() {
        repeatHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacks(reconnectRunnable)
        stopNsdDiscovery()
        super.onPause()
    }

    // Volume físico do Xiaomi Mi 9 controla o volume do HY320 via Wi-Fi
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isConnected) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    sendKeyEvent(24)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    sendKeyEvent(25)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (isConnected && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun initIr() {
        irManager = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
    }

    private fun sendIrPower() {
        val manager = irManager ?: (getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager)
        if (manager == null || !manager.hasIrEmitter()) {
            Toast.makeText(this, "Emissor IR não encontrado neste aparelho", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            manager.transmit(irPowerFreq, irPowerPattern)
            blinkLed("#FF5252")
            Toast.makeText(this, "Sinal IR Power enviado!", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Erro no IR: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun prefs() = getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private fun getSavedIp(): String = prefs().getString(keyIp, defaultIp) ?: defaultIp

    private fun getSavedPort(): Int = prefs().getInt(keyPort, defaultPort)

    private fun saveHost(ip: String, port: Int) {
        prefs().edit()
            .putString(keyIp, ip)
            .putInt(keyPort, port)
            .apply()
    }

    private fun getCachedPackage(appKey: String): String? =
        prefs().getString(keyPkgPrefix + appKey, null)

    private fun saveCachedPackage(appKey: String, pkg: String?) {
        val editor = prefs().edit()
        if (pkg.isNullOrBlank()) editor.remove(keyPkgPrefix + appKey)
        else editor.putString(keyPkgPrefix + appKey, pkg)
        editor.apply()
    }

    private fun loadOrCreateKeyPair(): AdbKeyPair {
        val priv = File(filesDir, "adbkey")
        val pub = File(filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) {
            AdbKeyPair.generate(priv, pub)
        }
        return AdbKeyPair.read(priv, pub)
    }

    private fun runAdbTask(block: () -> Unit) {
        if (adbExecutor.isShutdown) return
        try {
            adbExecutor.execute(block)
        } catch (_: Exception) {
        }
    }

    private fun closeClientAsync(client: Dadb?) {
        if (client == null) return
        Thread {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun connectAdb(silent: Boolean = false) {
        val ip = getSavedIp().trim()
        val port = getSavedPort()
        if (ip.isEmpty()) {
            updateStatus("Toque em CONFIG IP para definir o projetor", "#FFC107")
            if (!silent) runOnUiThread { showIpConfigDialog() }
            return
        }
        if (isConnecting) return
        isConnecting = true
        mainHandler.removeCallbacks(reconnectRunnable)
        updateStatus("Conectando em $ip:$port...", "#FFC107")

        runAdbTask {
            try {
                val oldClient = dadb
                dadb = null
                isConnected = false
                try {
                    oldClient?.close()
                } catch (_: Exception) {
                }

                // Checagem rápida de 1,5s para não prender a fila quando o HY320 está desligado
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), 1500)
                }

                val keyPair = loadOrCreateKeyPair()
                val client = Dadb.create(ip, port, keyPair)
                client.shell("echo ok")
                dadb = client
                isConnected = true
                fetchScreenSize(client)
                updateStatus("Wi-Fi Conectado: $ip", "#4CAF50")
            } catch (_: Exception) {
                isConnected = false
                dadb = null
                updateStatus("Sem conexão Wi-Fi ($ip)", "#E53935")
            } finally {
                isConnecting = false
            }
        }
    }

    private fun fetchScreenSize(client: Dadb) {
        try {
            val out = client.shell("wm size").allOutput
            val overrideMatch = Regex("""Override size:\s*(\d+)x(\d+)""").find(out)
            val physicalMatch = Regex("""Physical size:\s*(\d+)x(\d+)""").find(out)
            val match = overrideMatch ?: physicalMatch
            if (match != null) {
                val w = match.groupValues[1].toIntOrNull()
                val h = match.groupValues[2].toIntOrNull()
                if (w != null && h != null && w > 0 && h > 0) {
                    screenWidth = w
                    screenHeight = h
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun handleConnectionLost() {
        val oldClient = dadb
        dadb = null
        val wasConnected = isConnected
        isConnected = false
        try {
            oldClient?.close()
        } catch (_: Exception) {
        }
        if (wasConnected) {
            updateStatus("Conexão perdida — reconectando...", "#E53935")
            mainHandler.removeCallbacks(reconnectRunnable)
            mainHandler.postDelayed(reconnectRunnable, 2000)
        }
    }

    private fun sendShell(command: String) {
        val client = dadb
        if (!isConnected || client == null) {
            runOnUiThread {
                Toast.makeText(this, "Desconectado — toque em RECONECTAR", Toast.LENGTH_SHORT).show()
            }
            return
        }
        runAdbTask {
            try {
                client.shell(command)
                blinkLed()
            } catch (_: Exception) {
                handleConnectionLost()
            }
        }
    }

    private fun sendKeyEvent(keyCode: Int) {
        sendShell("input keyevent $keyCode")
    }

    private fun sendBackspaces(count: Int) {
        if (count <= 0) return
        if (count == 1) {
            sendKeyEvent(67)
        } else {
            val safeCount = count.coerceAtMost(200)
            sendShell("i=0; while [ \$i -lt $safeCount ]; do input keyevent 67; i=\$((i+1)); done")
        }
    }

    // Atalhos de apps com cache de pacote e suporte a LEANBACK_LAUNCHER
    private fun launchApp(appKey: String, appName: String, candidatePackages: List<String>, searchKeyword: String) {
        val client = dadb
        if (!isConnected || client == null) {
            Toast.makeText(this, "Conecte no Wi-Fi primeiro", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Abrindo $appName...", Toast.LENGTH_SHORT).show()
        val pkgRegex = Regex("""^[a-zA-Z0-9._]+$""")

        runAdbTask {
            try {
                var targetPkg: String? = null

                // 1. Verifica cache salvo
                val cached = getCachedPackage(appKey)
                if (!cached.isNullOrBlank() && pkgRegex.matches(cached)) {
                    if (client.shell("pm path $cached").allOutput.contains("package:")) {
                        targetPkg = cached
                    } else {
                        saveCachedPackage(appKey, null)
                    }
                }

                // 2. Testa lista de pacotes mais comuns
                if (targetPkg == null) {
                    for (pkg in candidatePackages) {
                        if (client.shell("pm path $pkg").allOutput.contains("package:")) {
                            targetPkg = pkg
                            break
                        }
                    }
                }

                // 3. Fallback: busca dinâmica filtrando pacotes auxiliares comuns
                if (targetPkg == null) {
                    val search = client.shell("pm list packages | grep -i $searchKeyword").allOutput
                    targetPkg = search.lines()
                        .mapNotNull { line ->
                            if (line.startsWith("package:")) line.removePrefix("package:").trim() else null
                        }
                        .filter { pkg ->
                            pkgRegex.matches(pkg) &&
                                !pkg.contains("stub", ignoreCase = true) &&
                                !pkg.contains("overlay", ignoreCase = true) &&
                                !pkg.contains("service", ignoreCase = true)
                        }
                        .minByOrNull { it.length }
                }

                if (targetPkg.isNullOrBlank()) {
                    runOnUiThread {
                        Toast.makeText(this, "$appName não encontrado no HY320", Toast.LENGTH_SHORT).show()
                    }
                    return@runAdbTask
                }

                saveCachedPackage(appKey, targetPkg)

                val leanback = client.shell("monkey -p $targetPkg -c android.intent.category.LEANBACK_LAUNCHER 1")
                val leanbackOk = leanback.exitCode == 0 && !leanback.allOutput.contains("No activities found")
                if (!leanbackOk) {
                    val standard = client.shell("monkey -p $targetPkg -c android.intent.category.LAUNCHER 1")
                    if (standard.exitCode != 0 || standard.allOutput.contains("No activities found")) {
                        runOnUiThread {
                            Toast.makeText(this, "Não foi possível abrir $appName ($targetPkg)", Toast.LENGTH_SHORT).show()
                        }
                        return@runAdbTask
                    }
                }
                blinkLed("#4CAF50")
            } catch (_: Exception) {
                handleConnectionLost()
            }
        }
    }

    // Menu de energia avançado com confirmação e leitura do resultado
    private fun showPowerMenuDialog() {
        if (!isConnected) {
            Toast.makeText(this, "Conecte no Wi-Fi primeiro", Toast.LENGTH_SHORT).show()
            return
        }
        val options = arrayOf("Suspender / Acordar (Power)", "Reiniciar HY320", "Desligar HY320")
        AlertDialog.Builder(this)
            .setTitle("Energia do HY320")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> sendKeyEvent(26)
                    1 -> confirmAndRunPower(
                        "Reiniciar HY320",
                        "Tem certeza de que deseja reiniciar o projetor agora?",
                        "reboot",
                        "Reiniciando projetor..."
                    )
                    2 -> confirmAndRunPower(
                        "Desligar HY320",
                        "Tem certeza de que deseja desligar o projetor? Para ligar novamente, use o botão POWER IR.",
                        "reboot -p",
                        "Desligando projetor..."
                    )
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmAndRunPower(title: String, message: String, command: String, sentToast: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Confirmar") { _, _ ->
                runAdbTask {
                    val client = dadb ?: run {
                        runOnUiThread {
                            Toast.makeText(this, "Desconectado — reconecte primeiro", Toast.LENGTH_SHORT).show()
                        }
                        return@runAdbTask
                    }
                    try {
                        val res = client.shell(command)
                        val out = res.allOutput.trim()
                        val denied = out.contains("denied", ignoreCase = true) ||
                            out.contains("not allowed", ignoreCase = true) ||
                            out.contains("permission", ignoreCase = true) ||
                            out.contains("failed", ignoreCase = true)
                        if (res.exitCode != 0 || denied) {
                            runOnUiThread {
                                val detail = if (out.isNotEmpty()) ": $out" else " (código ${res.exitCode})"
                                Toast.makeText(this, "Comando bloqueado pelo HY320$detail", Toast.LENGTH_LONG).show()
                            }
                        } else {
                            runOnUiThread {
                                Toast.makeText(this, sentToast, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } catch (_: Exception) {
                        // A queda imediata do socket após reboot/reboot -p indica que o sistema já está desligando
                        runOnUiThread {
                            Toast.makeText(this, sentToast, Toast.LENGTH_SHORT).show()
                        }
                        handleConnectionLost()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // Remove acentos e caracteres fora do ASCII imprimível (evita travar input text com emojis)
    private fun sanitizeForAdbInput(raw: String): String {
        val noCedilla = raw.replace("ç", "c").replace("Ç", "C")
        val normalized = Normalizer.normalize(noCedilla, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return normalized.filter { it.code in 32..126 }
    }

    // Escape seguro em aspas simples POSIX
    private fun sendText(text: String) {
        val filtered = sanitizeForAdbInput(text)
        if (filtered.isEmpty()) return
        val escaped = filtered
            .replace("'", "'\\''")
            .replace(" ", "%s")
        sendShell("input text '$escaped'")
    }

    // Modo Touchpad com resolução real (wm size) e botões rápidos de rolagem
    @SuppressLint("ClickableViewAccessibility")
    private fun showTouchpadDialog() {
        if (!isConnected) {
            Toast.makeText(this, "Conecte no Wi-Fi primeiro", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = AlertDialog.Builder(this).create()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createRoundedDrawable("#1A1A1F", 28f, "#2E2E38", 2)
            setPadding(dp(16f).toInt(), dp(16f).toInt(), dp(16f).toInt(), dp(14f).toInt())
        }

        val title = TextView(this).apply {
            text = "Touchpad / Mouse Wi-Fi"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Resolução ${screenWidth}x${screenHeight} — toque para clicar ou arraste para rolar"
            setTextColor(Color.parseColor("#9A9AB0"))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, dp(4f).toInt(), 0, dp(10f).toInt())
        }
        card.addView(title)
        card.addView(subtitle)

        var startX = 0f
        var startY = 0f

        val pad = View(this).apply {
            background = createRoundedDrawable("#111116", 18f, "#3A3A48", 2)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(190f).toInt()
            ).apply { setMargins(0, 0, 0, dp(10f).toInt()) }

            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.x
                        startY = event.y
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - startX
                        val dy = event.y - startY
                        val w = v.width.coerceAtLeast(1).toFloat()
                        val h = v.height.coerceAtLeast(1).toFloat()
                        val targetW = screenWidth.coerceAtLeast(1)
                        val targetH = screenHeight.coerceAtLeast(1)

                        val x1 = ((startX / w) * targetW).toInt().coerceIn(0, targetW)
                        val y1 = ((startY / h) * targetH).toInt().coerceIn(0, targetH)
                        val x2 = ((event.x / w) * targetW).toInt().coerceIn(0, targetW)
                        val y2 = ((event.y / h) * targetH).toInt().coerceIn(0, targetH)

                        if (abs(dx) < 18 && abs(dy) < 18) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            sendShell("input tap $x1 $y1")
                        } else {
                            sendShell("input swipe $x1 $y1 $x2 $y2 220")
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        // Ajusta a altura do touchpad à proporção real da tela do HY320
        pad.post {
            val aspect = screenHeight.toFloat() / screenWidth.coerceAtLeast(1).toFloat()
            val desiredHeight = (pad.width * aspect).toInt().coerceIn(dp(140f).toInt(), dp(260f).toInt())
            if (desiredHeight > 0 && pad.layoutParams.height != desiredHeight) {
                pad.layoutParams.height = desiredHeight
                pad.requestLayout()
            }
        }
        card.addView(pad)

        val cx = screenWidth / 2
        val yTop = (screenHeight * 0.25f).toInt()
        val yBottom = (screenHeight * 0.75f).toInt()
        card.addView(createRow(
            createBtn("▲ SUBIR", "#2C2C34", "#454552", 128, 40, 16f, 11f) {
                sendShell("input swipe $cx $yTop $cx $yBottom 240")
            },
            createBtn("▼ DESCER", "#2C2C34", "#454552", 128, 40, 16f, 11f) {
                sendShell("input swipe $cx $yBottom $cx $yTop 240")
            }
        ))

        card.addView(createRow(
            createBtn("↩ VOLTAR", "#26262E", "#3E3E4A", 92, 42, 16f, 11f) { sendKeyEvent(4) },
            createBtn("OK / CLICK", "#1E88E5", "#1565C0", 98, 42, 16f, 11f) { sendKeyEvent(23) },
            createBtn("FECHAR", "#4A1C1C", "#7A2828", 80, 42, 16f, 11f) { dialog.dismiss() }
        ))

        dialog.setView(card)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
    }

    // Busca automática via NsdManager com MulticastLock (MIUI) e fila sequencial
    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("hy320_adb_nsd")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun stopNsdDiscovery() {
        mainHandler.removeCallbacks(nsdTimeoutRunnable)
        val listener = discoveryListener
        discoveryListener = null
        isResolvingService = false
        synchronized(nsdQueue) { nsdQueue.clear() }
        if (listener != null) {
            try {
                nsdManager?.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
        releaseMulticastLock()
    }

    @Suppress("DEPRECATION")
    private fun resolveNextService(
        manager: NsdManager,
        ipInput: EditText,
        portInput: EditText,
        statusLabel: TextView
    ) {
        if (discoveryListener == null) return
        val next = synchronized(nsdQueue) {
            if (nsdQueue.isEmpty()) {
                isResolvingService = false
                null
            } else {
                isResolvingService = true
                nsdQueue.removeFirst()
            }
        } ?: return

        manager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                resolveNextService(manager, ipInput, portInput, statusLabel)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress
                val port = if (serviceInfo.port > 0) serviceInfo.port else 5555
                if (host != null && host.contains(".")) {
                    runOnUiThread {
                        ipInput.setText(host)
                        portInput.setText(port.toString())
                        statusLabel.text = "Encontrado: $host:$port"
                    }
                    stopNsdDiscovery()
                } else {
                    resolveNextService(manager, ipInput, portInput, statusLabel)
                }
            }
        })
    }

    private fun startNsdSearch(ipInput: EditText, portInput: EditText, statusLabel: TextView) {
        val manager = nsdManager ?: run {
            statusLabel.text = "Busca não disponível neste aparelho"
            return
        }
        stopNsdDiscovery()
        activeSearchStatusLabel = statusLabel
        statusLabel.text = "Procurando HY320 no Wi-Fi..."
        acquireMulticastLock()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType?.contains("_adb._tcp") != true) return
                var shouldStart = false
                synchronized(nsdQueue) {
                    nsdQueue.addLast(service)
                    if (!isResolvingService) {
                        isResolvingService = true
                        shouldStart = true
                    }
                }
                if (shouldStart) {
                    resolveNextService(manager, ipInput, portInput, statusLabel)
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopNsdDiscovery()
                runOnUiThread { statusLabel.text = "Falha na busca (erro $errorCode)" }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        discoveryListener = listener
        try {
            manager.discoverServices("_adb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            mainHandler.postDelayed(nsdTimeoutRunnable, 8000)
        } catch (e: Exception) {
            stopNsdDiscovery()
            statusLabel.text = "Erro ao buscar: ${e.message}"
        }
    }

    private fun showIpConfigDialog() {
        val dialog = AlertDialog.Builder(this).create()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createRoundedDrawable("#1A1A1F", 24f, "#2E2E38", 2)
            setPadding(dp(18f).toInt(), dp(18f).toInt(), dp(18f).toInt(), dp(16f).toInt())
        }

        val title = TextView(this).apply {
            text = "Configurar IP do HY320"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8f).toInt())
        }
        card.addView(title)

        val searchStatus = TextView(this).apply {
            text = "Digite o IP ou toque em BUSCAR na rede"
            setTextColor(Color.parseColor("#9A9AB0"))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10f).toInt())
        }
        card.addView(searchStatus)

        val ipInput = EditText(this).apply {
            setText(getSavedIp())
            hint = "Digite o IP do projetor"
            setHintTextColor(Color.parseColor("#7A7A8C"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            background = createRoundedDrawable("#111116", 12f, "#2E2E38", 2)
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10f).toInt()) }
        }
        card.addView(ipInput)

        val portInput = EditText(this).apply {
            setText(getSavedPort().toString())
            hint = "Porta (5555)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setHintTextColor(Color.parseColor("#7A7A8C"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            background = createRoundedDrawable("#111116", 12f, "#2E2E38", 2)
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12f).toInt()) }
        }
        card.addView(portInput)

        card.addView(createRow(
            createBtn("BUSCAR NO WI-FI", "#2E7D32", "#1B5E20", 248, 42, 16f, 11f) {
                startNsdSearch(ipInput, portInput, searchStatus)
            }
        ))

        card.addView(createRow(
            createBtn("CANCELAR", "#2C2C34", "#454552", 120, 42, 16f, 11f) {
                stopNsdDiscovery()
                dialog.dismiss()
            },
            createBtn("SALVAR", "#1976D2", "#0D47A1", 120, 42, 16f, 11f) {
                stopNsdDiscovery()
                val newIp = ipInput.text.toString().trim()
                val newPort = portInput.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: defaultPort
                if (newIp.isEmpty()) {
                    Toast.makeText(this, "Informe o IP do projetor", Toast.LENGTH_SHORT).show()
                    return@createBtn
                }
                saveHost(newIp, newPort)
                dialog.dismiss()
                connectAdb()
            }
        ))

        dialog.setOnDismissListener {
            activeSearchStatusLabel = null
            stopNsdDiscovery()
        }
        dialog.setView(card)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun createRoundedDrawable(colorHex: String, radiusDp: Float, strokeHex: String? = null, strokeWidth: Int = 2): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp)
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) {
                setStroke(strokeWidth, Color.parseColor(strokeHex))
            }
        }
    }

    private fun createButtonSelector(normalHex: String, pressedHex: String, radiusDp: Float, strokeHex: String = "#3A3A46"): StateListDrawable {
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), createRoundedDrawable(pressedHex, radiusDp, strokeHex, 2))
            addState(intArrayOf(), createRoundedDrawable(normalHex, radiusDp, strokeHex, 1))
        }
    }

    private fun updateStatus(message: String, ledColorHex: String) {
        currentLedColor = ledColorHex
        if (!::statusText.isInitialized || !::statusLed.isInitialized) return
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            statusText.text = message
            (statusLed.background as? GradientDrawable)?.setColor(Color.parseColor(ledColorHex))
        }
    }

    private fun blinkLed(flashColorHex: String = "#80E27E") {
        if (!::statusLed.isInitialized) return
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            (statusLed.background as? GradientDrawable)?.setColor(Color.parseColor(flashColorHex))
            mainHandler.postDelayed({
                if (!isDestroyed) {
                    (statusLed.background as? GradientDrawable)?.setColor(Color.parseColor(currentLedColor))
                }
            }, 80)
        }
    }

    private fun setupUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0D0F"))
            isFillViewport = true
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt())
        }

        val remoteBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = createRoundedDrawable("#1A1A1F", 38f, "#2E2E38", 3)
            setPadding(dp(14f).toInt(), dp(18f).toInt(), dp(14f).toInt(), dp(22f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Visor de status com LED colorido
        val statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createRoundedDrawable("#111116", 16f, "#262633", 2)
            setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(12f).toInt())
            }
        }

        statusLed = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10f).toInt(), dp(10f).toInt()).apply {
                setMargins(0, 0, dp(8f).toInt(), 0)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(currentLedColor))
            }
        }

        statusText = TextView(this).apply {
            text = "Iniciando controle Wi-Fi..."
            setTextColor(Color.parseColor("#D6EBFF"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        statusBox.addView(statusLed)
        statusBox.addView(statusText)
        remoteBody.addView(statusBox)

        // Linha 1: CONFIG IP | RECONECTAR
        remoteBody.addView(createRow(
            createBtn("CONFIG IP", "#1976D2", "#0D47A1", 132, 44, 22f) { showIpConfigDialog() },
            createBtn("RECONECTAR", "#2C2C34", "#454552", 132, 44, 22f) { connectAdb() }
        ))

        // Linha 2: POWER IR | POWER WI-FI (segurar abre menu Reiniciar/Desligar)
        val powerWifiBtn = createBtn("POWER WI-FI", "#8E24AA", "#6A1B9A", 132, 44, 22f, 12f) {
            sendKeyEvent(26)
        }
        powerWifiBtn.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showPowerMenuDialog()
            true
        }
        remoteBody.addView(createRow(
            createBtn("POWER IR", "#C62828", "#8E0000", 132, 44, 22f, 12f) { sendIrPower() },
            powerWifiBtn
        ))

        // Atalhos rápidos de apps (YouTube, Netflix, UniTV)
        remoteBody.addView(createRow(
            createBtn("YOUTUBE", "#B71C1C", "#7F0000", 86, 40, 18f, 10f) {
                launchApp(
                    "youtube",
                    "YouTube",
                    listOf("com.google.android.youtube.tv", "com.google.android.youtube", "com.liskovsoft.smarttubetv.beta"),
                    "youtube"
                )
            },
            createBtn("NETFLIX", "#212128", "#3D0E12", 86, 40, 18f, 10f) {
                launchApp(
                    "netflix",
                    "Netflix",
                    listOf("com.netflix.ninja", "com.netflix.mediaclient"),
                    "netflix"
                )
            },
            createBtn("UNITV", "#1565C0", "#0D47A1", 86, 40, 18f, 10f) {
                launchApp(
                    "unitv",
                    "UniTV",
                    listOf("com.unitv.tv", "com.global.unitv", "com.valor.mfc.droid.tvapp.generic", "com.uni.tv"),
                    "unitv"
                )
            }
        ))

        // D-Pad circular (repetição suave ao segurar)
        val dpadBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = createRoundedDrawable("#141418", 110f, "#262630", 2)
            setPadding(dp(10f).toInt(), dp(10f).toInt(), dp(10f).toInt(), dp(10f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(10f).toInt(), 0, dp(10f).toInt())
            }
        }

        dpadBox.addView(createRow(
            createBtn("▲", "#24242C", "#3A3A48", 64, 52, 20f, 18f, repeatable = true) { sendKeyEvent(19) }
        ))
        dpadBox.addView(createRow(
            createBtn("◄", "#24242C", "#3A3A48", 64, 52, 20f, 18f, repeatable = true) { sendKeyEvent(21) },
            createBtn("OK", "#1E88E5", "#1565C0", 72, 58, 29f, 15f) { sendKeyEvent(23) },
            createBtn("►", "#24242C", "#3A3A48", 64, 52, 20f, 18f, repeatable = true) { sendKeyEvent(22) }
        ))
        dpadBox.addView(createRow(
            createBtn("▼", "#24242C", "#3A3A48", 64, 52, 20f, 18f, repeatable = true) { sendKeyEvent(20) }
        ))
        remoteBody.addView(dpadBox)

        // Navegação: Voltar (4) | Home (3) | Menu (82)
        remoteBody.addView(createRow(
            createBtn("↩ VOLTAR", "#26262E", "#3E3E4A", 88, 46, 22f) { sendKeyEvent(4) },
            createBtn("⌂ HOME", "#26262E", "#3E3E4A", 84, 46, 22f) { sendKeyEvent(3) },
            createBtn("☰ MENU", "#26262E", "#3E3E4A", 84, 46, 22f) { sendKeyEvent(82) }
        ))

        // Mídia: « -10s (89) | Play/Pause (85) | +10s » (90)
        remoteBody.addView(createRow(
            createBtn("« -10s", "#26262E", "#3E3E4A", 84, 46, 22f) { sendKeyEvent(89) },
            createBtn("⏯ PLAY", "#26262E", "#3E3E4A", 88, 46, 22f) { sendKeyEvent(85) },
            createBtn("+10s »", "#26262E", "#3E3E4A", 84, 46, 22f) { sendKeyEvent(90) }
        ))

        // Volume: - (25) | Mudo (164) | + (24)
        remoteBody.addView(createRow(
            createBtn("VOL -", "#26262E", "#3E3E4A", 84, 46, 22f, repeatable = true) { sendKeyEvent(25) },
            createBtn("MUDO", "#343440", "#4D4D5E", 84, 46, 22f) { sendKeyEvent(164) },
            createBtn("VOL +", "#26262E", "#3E3E4A", 84, 46, 22f, repeatable = true) { sendKeyEvent(24) }
        ))

        // Ferramentas: MOUSE | TECLADO | APAGAR
        remoteBody.addView(createRow(
            createBtn("🖱 MOUSE", "#00695C", "#004D40", 88, 48, 22f, 11f) { showTouchpadDialog() },
            createBtn("⌨ TECLADO", "#2E7D32", "#1B5E20", 98, 48, 22f, 11f) { showKeyboardDialog() },
            createBtn("⌫ APAGAR", "#3A2326", "#5C3136", 84, 48, 22f, 11f, repeatable = true) { sendKeyEvent(67) }
        ))

        // Rodapé limpo: SAIR fechando socket antes de finalizar
        remoteBody.addView(createRow(
            createBtn("SAIR", "#4A1C1C", "#7A2828", 220, 44, 22f, 12f) {
                stopNsdDiscovery()
                repeatHandler.removeCallbacksAndMessages(null)
                mainHandler.removeCallbacksAndMessages(null)
                val clientToClose = dadb
                dadb = null
                isConnected = false
                Thread {
                    try {
                        clientToClose?.close()
                    } catch (_: Exception) {
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            finishAndRemoveTask()
                        }
                    }
                }.start()
            }
        ))

        outer.addView(remoteBody)
        scroll.addView(outer)
        setContentView(scroll)
    }

    private fun createRow(vararg buttons: Button): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(3f).toInt(), 0, dp(3f).toInt())
            buttons.forEach { addView(it) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBtn(
        label: String,
        bgColor: String = "#2A2A32",
        pressedColor: String = "#40404C",
        widthDp: Int = 84,
        heightDp: Int = 50,
        radiusDp: Float = 20f,
        textSp: Float = 12f,
        repeatable: Boolean = false,
        action: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            background = createButtonSelector(bgColor, pressedColor, radiusDp)
            textSize = textSp
            isAllCaps = false
            isHapticFeedbackEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                dp(widthDp.toFloat()).toInt(),
                dp(heightDp.toFloat()).toInt()
            ).apply {
                setMargins(dp(4f).toInt(), dp(3f).toInt(), dp(4f).toInt(), dp(3f).toInt())
            }

            if (repeatable) {
                val repeatRunnable = object : Runnable {
                    override fun run() {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        action()
                        repeatHandler.postDelayed(this, 220)
                    }
                }
                setOnTouchListener { v, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            v.isPressed = true
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            action()
                            repeatHandler.postDelayed(repeatRunnable, 450)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            repeatHandler.removeCallbacks(repeatRunnable)
                            true
                        }
                        else -> false
                    }
                }
            } else {
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    action()
                }
            }
        }
    }

    // Teclado Wi-Fi sincronizado com corretor, filtro ASCII, Enter do teclado e botão COLAR
    private fun showKeyboardDialog() {
        if (!isConnected) {
            Toast.makeText(this, "Conecte no Wi-Fi primeiro", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = AlertDialog.Builder(this).create()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createRoundedDrawable("#1A1A1F", 28f, "#2E2E38", 2)
            setPadding(dp(18f).toInt(), dp(18f).toInt(), dp(18f).toInt(), dp(16f).toInt())
        }

        val title = TextView(this).apply {
            text = "Teclado Wi-Fi (Ao Vivo)"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12f).toInt())
        }
        card.addView(title)

        val input = EditText(this).apply {
            hint = "Digite aqui..."
            setHintTextColor(Color.parseColor("#7A7A8C"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = createRoundedDrawable("#111116", 14f, "#2E2E38", 2)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(14f).toInt())
            }
        }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                sendKeyEvent(66)
                true
            } else {
                false
            }
        }
        card.addView(input)

        var lastSent = ""
        var ignoreTextChange = false

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (ignoreTextChange) return
                val currentSanitized = sanitizeForAdbInput(s?.toString().orEmpty())
                if (currentSanitized == lastSent) return

                val minLen = minOf(lastSent.length, currentSanitized.length)
                var prefixLen = 0
                while (prefixLen < minLen && lastSent[prefixLen] == currentSanitized[prefixLen]) {
                    prefixLen++
                }

                val charsToDelete = (lastSent.length - prefixLen).coerceAtMost(200)
                val textToAdd = currentSanitized.substring(prefixLen)

                if (charsToDelete > 0 && textToAdd.isNotEmpty()) {
                    val escaped = textToAdd.replace("'", "'\\''").replace(" ", "%s")
                    sendShell("i=0; while [ \$i -lt $charsToDelete ]; do input keyevent 67; i=\$((i+1)); done; input text '$escaped'")
                } else if (charsToDelete > 0) {
                    sendBackspaces(charsToDelete)
                } else if (textToAdd.isNotEmpty()) {
                    sendText(textToAdd)
                }

                lastSent = currentSanitized
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        card.addView(createRow(
            createBtn("ESPAÇO", "#2C2C34", "#454552", 86, 44, 16f, 11f) { sendKeyEvent(62) },
            createBtn("⌫ APAGAR", "#3A2326", "#5C3136", 94, 44, 16f, 11f, repeatable = true) { sendKeyEvent(67) },
            createBtn("ENTER", "#1E88E5", "#1565C0", 80, 44, 16f, 11f) { sendKeyEvent(66) }
        ))

        card.addView(createRow(
            createBtn("COLAR", "#00695C", "#004D40", 86, 42, 16f, 11f) {
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val pasteText = clip?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (pasteText.isNotEmpty()) {
                    sendText(pasteText)
                    Toast.makeText(this, "Texto enviado!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Área de transferência vazia", Toast.LENGTH_SHORT).show()
                }
            },
            createBtn("LIMPAR", "#26262E", "#3E3E4A", 86, 42, 16f, 11f) {
                val len = lastSent.length
                ignoreTextChange = true
                input.setText("")
                lastSent = ""
                ignoreTextChange = false
                if (len > 0) {
                    sendBackspaces(len)
                }
            },
            createBtn("FECHAR", "#4A1C1C", "#7A2828", 88, 42, 16f, 11f) {
                dialog.dismiss()
            }
        ))

        dialog.setView(card)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    override fun onDestroy() {
        stopNsdDiscovery()
        repeatHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)
        val clientToClose = dadb
        dadb = null
        isConnected = false
        closeClientAsync(clientToClose)
        adbExecutor.shutdownNow()
        super.onDestroy()
    }
}
