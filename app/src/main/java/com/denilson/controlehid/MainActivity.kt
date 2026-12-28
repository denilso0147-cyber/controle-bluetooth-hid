package com.denilson.controlehid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.ConsumerIrManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.concurrent.Executors
import kotlin.system.exitProcess

class MainActivity : AppCompatActivity() {

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedHost: BluetoothDevice? = null
    private var irManager: ConsumerIrManager? = null

    private lateinit var statusText: TextView
    private lateinit var statusLed: View

    private var currentLedColor = "#FFC107"
    private var isExiting = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hidExecutor = Executors.newSingleThreadExecutor()
    private val prefsName = "controle_hid_prefs"
    private val keyLastDevice = "last_device_address"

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

    // Descritor HID combinado: ID 1 = Teclado, ID 2 = Mídia (Power/Volume/Home/Back/Play/Skip)
    private val hidDescriptor = byteArrayOf(
        // Report ID 1: Keyboard
        0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x01,
        0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(), 0x15, 0x00, 0x25, 0x01,
        0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
        0x95.toByte(), 0x01, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
        0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81.toByte(), 0x00,
        0xC0.toByte(),

        // Report ID 2: Consumer Control (Mídia e Power)
        0x05, 0x0C, 0x09, 0x01, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x02,
        0x15, 0x00, 0x26, 0xFF.toByte(), 0x03, 0x19, 0x00, 0x2A, 0xFF.toByte(), 0x03,
        0x75, 0x10, 0x95.toByte(), 0x01, 0x81.toByte(), 0x00,
        0xC0.toByte()
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.all { it }) {
            ensureBluetoothEnabledAndStart()
        } else {
            updateStatus("Permissão de Bluetooth negada", "#E53935")
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        initBluetoothHid()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setupUi()
            initIr()
            requestIgnoreBatteryOptimization()
            checkPermissionsAndStart()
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

    // Volume físico do celular controla o volume do projetor enquanto o app estiver aberto
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (connectedHost != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    sendConsumer(0x00E9)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    sendConsumer(0x00EA)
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

    private fun requestIgnoreBatteryOptimization() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
        } catch (_: Exception) {
        }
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
            text = "Iniciando controle..."
            setTextColor(Color.parseColor("#D6EBFF"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        statusBox.addView(statusLed)
        statusBox.addView(statusText)
        remoteBody.addView(statusBox)

        // Linha 1: BT LISTA | RECONECTAR
        remoteBody.addView(createRow(
            createBtn("BT LISTA", "#1976D2", "#0D47A1", 132, 46, 23f) { showPairedDevicesDialog() },
            createBtn("RECONECTAR", "#2C2C34", "#454552", 132, 46, 23f) { tryReconnectLastDevice() }
        ))

        // Linha 2: POWER IR (somente infravermelho) | POWER BT (somente Bluetooth)
        remoteBody.addView(createRow(
            createBtn("POWER IR", "#C62828", "#8E0000", 132, 46, 23f, 12f) {
                sendIrPower()
            },
            createBtn("POWER BT", "#8E24AA", "#6A1B9A", 132, 46, 23f, 12f) {
                if (connectedHost != null) {
                    sendConsumer(0x0030)
                } else {
                    Toast.makeText(this, "Conecte no BT primeiro", Toast.LENGTH_SHORT).show()
                }
            }
        ))

        // D-Pad circular (com repetição suavizada ao segurar as setas)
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
            createBtn("▲", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKey(0x52) }
        ))
        dpadBox.addView(createRow(
            createBtn("◄", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKey(0x50) },
            createBtn("OK", "#1E88E5", "#1565C0", 72, 60, 30f, 15f) { sendKey(0x28) },
            createBtn("►", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKey(0x4F) }
        ))
        dpadBox.addView(createRow(
            createBtn("▼", "#24242C", "#3A3A48", 64, 54, 20f, 18f, repeatable = true) { sendKey(0x51) }
        ))
        remoteBody.addView(dpadBox)

        // Navegação: Voltar (AC Back 0x0224 + longo ESC 0x29) | Home | Menu
        val backBtn = createBtn("↩ VOLTAR", "#26262E", "#3E3E4A", 88, 48, 22f) {
            sendConsumer(0x0224)
        }
        backBtn.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            sendKey(0x29)
            true
        }

        remoteBody.addView(createRow(
            backBtn,
            createBtn("⌂ HOME", "#26262E", "#3E3E4A", 84, 48, 22f) { sendConsumer(0x0223) },
            createBtn("☰ MENU", "#26262E", "#3E3E4A", 84, 48, 22f) { sendKey(0x65) }
        ))

        // Mídia: « -10s | Play/Pause | +10s » (símbolos brancos)
        remoteBody.addView(createRow(
            createBtn("« -10s", "#26262E", "#3E3E4A", 84, 48, 22f) { sendConsumer(0x00B4) },
            createBtn("⏯ PLAY", "#26262E", "#3E3E4A", 88, 48, 22f) { sendConsumer(0x00CD) },
            createBtn("+10s »", "#26262E", "#3E3E4A", 84, 48, 22f) { sendConsumer(0x00B3) }
        ))

        // Volume: - | Mudo | + (com repetição suavizada ao segurar VOL - e VOL +)
        remoteBody.addView(createRow(
            createBtn("VOL -", "#26262E", "#3E3E4A", 84, 48, 22f, repeatable = true) { sendConsumer(0x00EA) },
            createBtn("MUDO", "#343440", "#4D4D5E", 84, 48, 22f) { sendConsumer(0x00E2) },
            createBtn("VOL +", "#26262E", "#3E3E4A", 84, 48, 22f, repeatable = true) { sendConsumer(0x00E9) }
        ))

        // Teclado: Apagar (0x2A Backspace) | Teclado | Enter
        remoteBody.addView(createRow(
            createBtn("⌫ APAGAR", "#3A2326", "#5C3136", 92, 50, 22f, repeatable = true) { sendKey(0x2A) },
            createBtn("⌨ TECLADO", "#2E7D32", "#1B5E20", 98, 50, 22f) { showKeyboardDialog() },
            createBtn("ENTER", "#26262E", "#3E3E4A", 70, 50, 22f) { sendKey(0x28) }
        ))

        // Rodapé limpo: apenas SAIR (toque curto desativa BT e fecha; segurar mantém BT ligado)
        val sairBtn = createBtn("SAIR", "#4A1C1C", "#7A2828", 220, 46, 23f, 12f) {
            exitApp(disableBluetooth = true)
        }
        sairBtn.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            Toast.makeText(this, "Fechando mantendo Bluetooth ligado...", Toast.LENGTH_SHORT).show()
            exitApp(disableBluetooth = false)
            true
        }
        remoteBody.addView(createRow(sairBtn))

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
        if (connectedHost == null) {
            Toast.makeText(this, "Conecte a um dispositivo em BT LISTA primeiro", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = AlertDialog.Builder(this).create()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createRoundedDrawable("#1A1A1F", 28f, "#2E2E38", 2)
            setPadding(dp(18f).toInt(), dp(18f).toInt(), dp(18f).toInt(), dp(16f).toInt())
        }

        val title = TextView(this).apply {
            text = "Teclado Bluetooth (Ao Vivo)"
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

        // Linha 1: Espaço | Apagar | Enter
        val quickRow1 = createRow(
            createBtn("ESPAÇO", "#2C2C34", "#454552", 90, 44, 16f, 11f) { sendKey(0x2C) },
            createBtn("⌫ APAGAR", "#3A2326", "#5C3136", 94, 44, 16f, 11f, repeatable = true) { sendKey(0x2A) },
            createBtn("ENTER", "#1E88E5", "#1565C0", 80, 44, 16f, 11f) { sendKey(0x28) }
        )
        card.addView(quickRow1)

        // Linha 2: Limpar | Fechar
        val quickRow2 = createRow(
            createBtn("LIMPAR", "#26262E", "#3E3E4A", 132, 42, 16f, 11f) {
                val len = input.text.length
                input.setText("")
                if (len > 0) {
                    hidExecutor.execute {
                        repeat(len) {
                            val host = connectedHost ?: return@execute
                            try {
                                hidDevice?.sendReport(host, 1, byteArrayOf(0x00, 0x00, 0x2A))
                                Thread.sleep(15)
                                hidDevice?.sendReport(host, 1, byteArrayOf(0x00, 0x00, 0x00))
                                Thread.sleep(25)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            },
            createBtn("FECHAR", "#4A1C1C", "#7A2828", 132, 42, 16f, 11f) {
                dialog.dismiss()
            }
        )
        card.addView(quickRow2)

        var lastText = ""
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val current = s?.toString() ?: ""
                if (current.length > lastText.length && current.startsWith(lastText)) {
                    val added = current.substring(lastText.length)
                    sendText(added)
                } else if (current.length < lastText.length && lastText.startsWith(current)) {
                    val diff = lastText.length - current.length
                    hidExecutor.execute {
                        repeat(diff) {
                            val host = connectedHost ?: return@execute
                            try {
                                hidDevice?.sendReport(host, 1, byteArrayOf(0x00, 0x00, 0x2A))
                                Thread.sleep(15)
                                hidDevice?.sendReport(host, 1, byteArrayOf(0x00, 0x00, 0x00))
                                Thread.sleep(25)
                            } catch (_: Exception) {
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

        // Já abre o teclado do celular automaticamente
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun normalizeChar(ch: Char): Char {
        if (ch == 'ç') return 'c'
        if (ch == 'Ç') return 'C'
        val normalized = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
        return normalized.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").firstOrNull() ?: ch
    }

    @SuppressLint("MissingPermission")
    private fun sendText(text: String, sendEnter: Boolean = false) {
        if (text.isEmpty() && !sendEnter) return
        val host = connectedHost ?: return

        hidExecutor.execute {
            try {
                for (raw in text) {
                    val ch = normalizeChar(raw)
                    val (modifier, keyCode) = charToHid(ch)
                    if (keyCode != 0) {
                        val press = byteArrayOf(modifier.toByte(), 0x00, keyCode.toByte())
                        val release = byteArrayOf(0x00, 0x00, 0x00)
                        hidDevice?.sendReport(host, 1, press)
                        Thread.sleep(20)
                        hidDevice?.sendReport(host, 1, release)
                        Thread.sleep(35)
                    }
                }
                if (sendEnter) {
                    hidDevice?.sendReport(host, 1, byteArrayOf(0x00, 0x00, 0x28))
                    Thread.sleep(20)
                    hidDevice?.sendReport(host, 1, byteArrayOf(0x00, 0x00, 0x00))
                }
                blinkLed()
            } catch (_: Exception) {
            }
        }
    }

    private fun charToHid(ch: Char): Pair<Int, Int> {
        val shift = 0x02
        return when (ch) {
            in 'a'..'z' -> 0 to (0x04 + (ch - 'a'))
            in 'A'..'Z' -> shift to (0x04 + (ch - 'A'))
            in '1'..'9' -> 0 to (0x1E + (ch - '1'))
            '0' -> 0 to 0x27
            ' ' -> 0 to 0x2C
            '\n' -> 0 to 0x28
            '-' -> 0 to 0x2D
            '_' -> shift to 0x2D
            '=' -> 0 to 0x2E
            '+' -> shift to 0x2E
            '.' -> 0 to 0x37
            ',' -> 0 to 0x36
            '/' -> 0 to 0x38
            '?' -> shift to 0x38
            ':' -> shift to 0x33
            ';' -> 0 to 0x33
            '@' -> shift to 0x1F
            '!' -> shift to 0x1E
            else -> 0 to 0
        }
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            ensureBluetoothEnabledAndStart()
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureBluetoothEnabledAndStart() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = manager.adapter
        if (bluetoothAdapter == null) {
            updateStatus("Bluetooth não suportado", "#E53935")
            return
        }
        if (!bluetoothAdapter!!.isEnabled) {
            updateStatus("Ative o Bluetooth...", "#FFC107")
            try {
                enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
                initBluetoothHid()
            }
        } else {
            initBluetoothHid()
        }
    }

    @SuppressLint("MissingPermission")
    private fun initBluetoothHid() {
        try {
            val serviceIntent = Intent(this, HidKeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (_: Exception) {
        }

        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = manager.adapter
        if (bluetoothAdapter == null || !bluetoothAdapter!!.isEnabled) {
            updateStatus("Ative o Bluetooth do celular!", "#FFC107")
            return
        }

        bluetoothAdapter?.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    hidDevice = proxy as BluetoothHidDevice
                    registerHidApp()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                hidDevice = null
            }
        }, BluetoothProfile.HID_DEVICE)
    }

    @SuppressLint("MissingPermission")
    private fun checkA2dpConflict(device: BluetoothDevice) {
        bluetoothAdapter?.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile == BluetoothProfile.A2DP && proxy != null) {
                    val isAudioConnected = proxy.connectedDevices.any { it.address == device.address }
                    bluetoothAdapter?.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    if (isAudioConnected) {
                        runOnUiThread {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("Áudio de mídia ativado")
                                .setMessage("O ${device.name ?: "dispositivo"} está conectado como Áudio de mídia. Desative essa opção nas configurações do Bluetooth para evitar quedas no controle.")
                                .setPositiveButton("Abrir Bluetooth") { _, _ ->
                                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                                }
                                .setNegativeButton("Agora não", null)
                                .show()
                        }
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    @SuppressLint("MissingPermission")
    private fun registerHidApp() {
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Controle Remoto TV",
            "Controle Bluetooth HID",
            "Denilson",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            hidDescriptor
        )

        val callback = object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                if (registered) {
                    updateStatus("Pronto! Toque em BT LISTA ou RECONECTAR.", "#FFC107")
                } else {
                    updateStatus("Falha ao registrar HID", "#E53935")
                }
            }

            override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                if (isExiting) return
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        connectedHost = device
                        device?.address?.let { saveLastDevice(it) }
                        updateStatus("Conectado: ${device?.name ?: "Dispositivo"}", "#4CAF50")
                        device?.let { checkA2dpConflict(it) }
                    }
                    BluetoothProfile.STATE_CONNECTING -> {
                        updateStatus("Conectando: ${device?.name ?: "Dispositivo"}...", "#FFC107")
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        connectedHost = null
                        updateStatus("Desconectado — toque em RECONECTAR", "#E53935")
                    }
                }
            }
        }

        hidDevice?.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
    }

    private fun saveLastDevice(address: String) {
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(keyLastDevice, address)
            .apply()
    }

    @SuppressLint("MissingPermission")
    private fun tryReconnectLastDevice() {
        if (isExiting) return
        val lastAddress = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(keyLastDevice, null) ?: run {
                Toast.makeText(this, "Nenhum aparelho salvo. Use BT LISTA primeiro.", Toast.LENGTH_SHORT).show()
                return
            }
        val device = bluetoothAdapter?.bondedDevices?.firstOrNull { it.address == lastAddress } ?: run {
            Toast.makeText(this, "Dispositivo salvo não encontrado nos pareados.", Toast.LENGTH_SHORT).show()
            return
        }
        updateStatus("Conectando em ${device.name ?: device.address}...", "#FFC107")
        hidDevice?.connect(device)
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevicesDialog() {
        val paired = bluetoothAdapter?.bondedDevices?.toList().orEmpty()
        if (paired.isEmpty()) {
            Toast.makeText(this, "Nenhum dispositivo pareado. Pareie a TV nas configurações primeiro.", Toast.LENGTH_LONG).show()
            return
        }

        val names = paired.map { "${it.name ?: "Sem nome"} (${it.address})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Escolha o dispositivo")
            .setItems(names) { _, index ->
                val device = paired[index]
                saveLastDevice(device.address)
                updateStatus("Conectando em ${device.name ?: device.address}...", "#FFC107")
                val ok = hidDevice?.connect(device) ?: false
                if (!ok) {
                    Toast.makeText(this, "Não foi possível iniciar conexão com este dispositivo.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun sendKey(keyCode: Int, modifier: Int = 0) {
        val host = connectedHost ?: run {
            Toast.makeText(this, "Conecte a um dispositivo em BT LISTA", Toast.LENGTH_SHORT).show()
            return
        }
        val press = byteArrayOf(modifier.toByte(), 0x00, keyCode.toByte())
        val release = byteArrayOf(0x00, 0x00, 0x00)
        hidExecutor.execute {
            try {
                hidDevice?.sendReport(host, 1, press)
                Thread.sleep(15)
                hidDevice?.sendReport(host, 1, release)
                blinkLed()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendConsumer(usageCode: Int) {
        val host = connectedHost ?: run {
            Toast.makeText(this, "Conecte a um dispositivo em BT LISTA", Toast.LENGTH_SHORT).show()
            return
        }
        val press = byteArrayOf((usageCode and 0xFF).toByte(), ((usageCode shr 8) and 0xFF).toByte())
        val release = byteArrayOf(0x00, 0x00)
        hidExecutor.execute {
            try {
                hidDevice?.sendReport(host, 2, press)
                Thread.sleep(15)
                hidDevice?.sendReport(host, 2, release)
                blinkLed()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun exitApp(disableBluetooth: Boolean) {
        isExiting = true
        try {
            mainHandler.removeCallbacksAndMessages(null)
            connectedHost?.let { host ->
                hidDevice?.disconnect(host)
            }
            connectedHost = null

            if (disableBluetooth) {
                try {
                    if (bluetoothAdapter?.isEnabled == true) {
                        bluetoothAdapter?.disable()
                    }
                } catch (_: Exception) {
                }
            }

            val stopIntent = Intent(this, HidKeepAliveService::class.java).apply {
                action = HidKeepAliveService.ACTION_STOP
            }
            startService(stopIntent)
        } catch (_: Exception) {
        } finally {
            finishAffinity()
            exitProcess(0)
        }
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        hidExecutor.shutdownNow()
        super.onDestroy()
    }
}
