package com.denilson.controlehid

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.ConsumerIrManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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
import java.text.Normalizer
import java.util.concurrent.Executors
import kotlin.system.exitProcess

class MainActivity : AppCompatActivity() {

    private var dadb: Dadb? = null
    private var irManager: ConsumerIrManager? = null
    private var isConnected = false

    private lateinit var statusText: TextView
    private lateinit var statusLed: View

    private var currentLedColor = "#FFC107"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val adbExecutor = Executors.newSingleThreadExecutor()

    private val prefsName = "controle_wifi_prefs"
    private val keyIp = "projector_ip"
    private val keyPort = "projector_port"
    private val defaultIp = "192.168.101.165"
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

    // Volume físico do Xiaomi Mi 9 controla o volume do HY320 via Wi-Fi
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isConnected) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    sendKeyEvent(24) // KEYCODE_VOLUME_UP
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    sendKeyEvent(25) // KEYCODE_VOLUME_DOWN
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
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

    private fun getSavedIp(): String {
        return getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(keyIp, defaultIp) ?: defaultIp
    }

    private fun getSavedPort(): Int {
        return getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getInt(keyPort, defaultPort)
    }

    private fun saveHost(ip: String, port: Int) {
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(keyIp, ip)
            .putInt(keyPort, port)
            .apply()
    }

    private fun loadOrCreateKeyPair(): AdbKeyPair {
        val priv = File(filesDir, "adbkey")
        val pub = File(filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) {
            AdbKeyPair.generate(priv, pub)
        }
        return AdbKeyPair.read(priv, pub)
    }

    private fun connectAdb() {
        val ip = getSavedIp()
        val port = getSavedPort()
        updateStatus("Conectando em $ip:$port...", "#FFC107")

        adbExecutor.execute {
            try {
                dadb?.close()
                val keyPair = loadOrCreateKeyPair()
                val client = Dadb.create(ip, port, keyPair)
                // Testa a conexão executando um comando leve
                client.shell("echo ok")
                dadb = client
                isConnected = true
                updateStatus("Wi-Fi Conectado: $ip", "#4CAF50")
            } catch (e: Exception) {
                isConnected = false
                dadb = null
                updateStatus("Sem conexão Wi-Fi ($ip)", "#E53935")
            }
        }
    }

    private fun sendKeyEvent(keyCode: Int) {
        val client = dadb
        if (!isConnected || client == null) {
            Toast.makeText(this, "Desconectado — toque em RECONECTAR", Toast.LENGTH_SHORT).show()
            return
        }
        adbExecutor.execute {
            try {
                client.shell("input keyevent $keyCode")
                blinkLed()
            } catch (_: Exception) {
                isConnected = false
                updateStatus("Conexão perdida — toque em RECONECTAR", "#E53935")
            }
        }
    }

    private fun normalizeText(raw: String): String {
        val noCedilla = raw.replace("ç", "c").replace("Ç", "C")
        val normalized = Normalizer.normalize(noCedilla, Normalizer.Form.NFD)
        return normalized.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
    }

    private fun sendText(text: String) {
        if (text.isEmpty()) return
        val client = dadb ?: return
        val clean = normalizeText(text)
            .replace("\"", "")
            .replace("'", "")
            .replace(" ", "%s")

        adbExecutor.execute {
            try {
                client.shell("input text \"$clean\"")
                blinkLed()
            } catch (_: Exception) {
                isConnected = false
                updateStatus("Conexão perdida — toque em RECONECTAR", "#E53935")
            }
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
            setPadding(0, 0, 0, dp(12f).toInt())
        }
        card.addView(title)

        val ipInput = EditText(this).apply {
            setText(getSavedIp())
            hint = "Ex: 192.168.101.165"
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
            setHintTextColor(Color.parseColor("#7A7A8C"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            background = createRoundedDrawable("#111116", 12f, "#2E2E38", 2)
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(14f).toInt()) }
        }
        card.addView(portInput)

        card.addView(createRow(
            createBtn("CANCELAR", "#2C2C34", "#454552", 120, 42, 16f, 11f) { dialog.dismiss() },
            createBtn("SALVAR", "#1976D2", "#0D47A1", 120, 42, 16f, 11f) {
                val newIp = ipInput.text.toString().trim().ifEmpty { defaultIp }
                val newPort = portInput.text.toString().trim().toIntOrNull() ?: defaultPort
                saveHost(newIp, newPort)
                dialog.dismiss()
                connectAdb()
            }
        ))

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
        runOnUiThread {
            statusText.text = message
            (statusLed.background as? GradientDrawable)?.setColor(Color.parseColor(ledColorHex))
        }
    }

    private fun blinkLed(flashColorHex: String = "#80E27E") {
        runOnUiThread {
            (statusLed.background as? GradientDrawable)?.setColor(Color.parseColor(flashColorHex))
            mainHandler.postDelayed({
                (statusLed.background as? GradientDrawable)?.setColor(Color.parseColor(currentLedColor))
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
                setMargins(0, 0, 0, dp(14f).toInt())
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
            createBtn("CONFIG IP", "#1976D2", "#0D47A1", 132, 46, 23f) { showIpConfigDialog() },
            createBtn("RECONECTAR", "#2C2C34", "#454552", 132, 46, 23f) { connectAdb() }
        ))

        // Linha 2: POWER IR (somente infravermelho) | POWER WI-FI (KEYCODE_POWER 26)
        remoteBody.addView(createRow(
            createBtn("POWER IR", "#C62828", "#8E0000", 132, 46, 23f, 12f) {
                sendIrPower()
            },
            createBtn("POWER WI-FI", "#8E24AA", "#6A1B9A", 132, 46, 23f, 12f) {
                sendKeyEvent(26)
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
                setMargins(0, dp(14f).toInt(), 0, dp(14f).toInt())
            }
        }

        dpadBox.addView(createRow(
            createBtn("▲", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKeyEvent(19) }
        ))
        dpadBox.addView(createRow(
            createBtn("◄", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKeyEvent(21) },
            createBtn("OK", "#1E88E5", "#1565C0", 72, 60, 30f, 15f) { sendKeyEvent(23) },
            createBtn("►", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKeyEvent(22) }
        ))
        dpadBox.addView(createRow(
            createBtn("▼", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKeyEvent(20) }
        ))
        remoteBody.addView(dpadBox)

        // Navegação: Voltar (4) | Home (3) | Menu (82)
        remoteBody.addView(createRow(
            createBtn("↩ VOLTAR", "#26262E", "#3E3E4A", 88, 48, 22f) { sendKeyEvent(4) },
            createBtn("⌂ HOME", "#26262E", "#3E3E4A", 84, 48, 22f) { sendKeyEvent(3) },
            createBtn("☰ MENU", "#26262E", "#3E3E4A", 84, 48, 22f) { sendKeyEvent(82) }
        ))

        // Mídia: « -10s (89 Rewind) | Play/Pause (85) | +10s » (90 Fast Forward)
        remoteBody.addView(createRow(
            createBtn("« -10s", "#26262E", "#3E3E4A", 84, 48, 22f) { sendKeyEvent(89) },
            createBtn("⏯ PLAY", "#26262E", "#3E3E4A", 88, 48, 22f) { sendKeyEvent(85) },
            createBtn("+10s »", "#26262E", "#3E3E4A", 84, 48, 22f) { sendKeyEvent(90) }
        ))

        // Volume: - (25) | Mudo (164) | + (24)
        remoteBody.addView(createRow(
            createBtn("VOL -", "#26262E", "#3E3E4A", 84, 48, 22f, repeatable = true) { sendKeyEvent(25) },
            createBtn("MUDO", "#343440", "#4D4D5E", 84, 48, 22f) { sendKeyEvent(164) },
            createBtn("VOL +", "#26262E", "#3E3E4A", 84, 48, 22f, repeatable = true) { sendKeyEvent(24) }
        ))

        // Teclado: Apagar (67) | Teclado | Enter (66)
        remoteBody.addView(createRow(
            createBtn("⌫ APAGAR", "#3A2326", "#5C3136", 92, 50, 22f, repeatable = true) { sendKeyEvent(67) },
            createBtn("⌨ TECLADO", "#2E7D32", "#1B5E20", 98, 50, 22f) { showKeyboardDialog() },
            createBtn("ENTER", "#26262E", "#3E3E4A", 70, 50, 22f) { sendKeyEvent(66) }
        ))

        // Rodapé limpo: apenas SAIR
        remoteBody.addView(createRow(
            createBtn("SAIR", "#4A1C1C", "#7A2828", 220, 46, 23f, 12f) {
                adbExecutor.execute {
                    try { dadb?.close() } catch (_: Exception) {}
                }
                finishAffinity()
                exitProcess(0)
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
                        mainHandler.postDelayed(this, 220)
                    }
                }
                setOnTouchListener { v, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            v.isPressed = true
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            action()
                            mainHandler.postDelayed(repeatRunnable, 450)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            mainHandler.removeCallbacks(repeatRunnable)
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
            background = createRoundedDrawable("#111116", 14f, "#2E2E38", 2)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(14f).toInt())
            }
        }
        card.addView(input)

        card.addView(createRow(
            createBtn("ESPAÇO", "#2C2C34", "#454552", 90, 44, 16f, 11f) { sendKeyEvent(62) },
            createBtn("⌫ APAGAR", "#3A2326", "#5C3136", 94, 44, 16f, 11f, repeatable = true) { sendKeyEvent(67) },
            createBtn("ENTER", "#1E88E5", "#1565C0", 80, 44, 16f, 11f) { sendKeyEvent(66) }
        ))

        card.addView(createRow(
            createBtn("LIMPAR", "#26262E", "#3E3E4A", 132, 42, 16f, 11f) {
                val len = input.text.length
                input.setText("")
                if (len > 0) {
                    val client = dadb ?: return@createBtn
                    adbExecutor.execute {
                        repeat(len) {
                            try { client.shell("input keyevent 67") } catch (_: Exception) {}
                        }
                    }
                }
            },
            createBtn("FECHAR", "#4A1C1C", "#7A2828", 132, 42, 16f, 11f) {
                dialog.dismiss()
            }
        ))

        var lastText = ""
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val current = s?.toString() ?: ""
                if (current.length > lastText.length && current.startsWith(lastText)) {
                    sendText(current.substring(lastText.length))
                } else if (current.length < lastText.length && lastText.startsWith(current)) {
                    val diff = lastText.length - current.length
                    val client = dadb
                    if (client != null) {
                        adbExecutor.execute {
                            repeat(diff) {
                                try { client.shell("input keyevent 67") } catch (_: Exception) {}
                            }
                        }
                    }
                }
                lastText = current
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        dialog.setView(card)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try { dadb?.close() } catch (_: Exception) {}
        adbExecutor.shutdownNow()
        super.onDestroy()
    }
}
