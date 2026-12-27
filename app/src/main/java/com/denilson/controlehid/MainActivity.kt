package com.denilson.controlehid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedHost: BluetoothDevice? = null

    private lateinit var statusText: TextView

    // Descritor HID combinado: ID 1 = Teclado, ID 2 = Mídia (Power/Volume/Home/Play)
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
            initBluetoothHid()
        } else {
            statusText.text = "Permissões de Bluetooth negadas"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setupUi()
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

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(32, 64, 32, 32)
        }

        statusText = TextView(this).apply {
            text = "Iniciando Bluetooth HID..."
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 24)
        }
        root.addView(statusText)

        // Barra de Conexão Bluetooth e Power
        root.addView(createRow(
            createBtn("CONECTAR BT", "#1E88E5") { showPairedDevicesDialog() },
            createBtn("DESCONECTAR", "#555555") { disconnectHost() },
            createBtn("POWER", "#D32F2F") { sendConsumer(0x0030) }
        ))

        // Linha Superior: Voltar | Home | Play/Pause
        root.addView(createRow(
            createBtn("VOLTAR") { sendKey(0x29) },
            createBtn("HOME") { sendConsumer(0x0223) },
            createBtn("PLAY") { sendConsumer(0x00CD) }
        ))

        // D-Pad: Cima
        root.addView(createRow(createBtn("▲") { sendKey(0x52) }))
        // D-Pad: Esquerda | OK | Direita
        root.addView(createRow(
            createBtn("◄") { sendKey(0x50) },
            createBtn("OK", "#3E3E3E") { sendKey(0x28) },
            createBtn("►") { sendKey(0x4F) }
        ))
        // D-Pad: Baixo
        root.addView(createRow(createBtn("▼") { sendKey(0x51) }))

        // Volume: - | Mudo | +
        root.addView(createRow(
            createBtn("VOL -") { sendConsumer(0x00EA) },
            createBtn("MUDO") { sendConsumer(0x00E2) },
            createBtn("VOL +") { sendConsumer(0x00E9) }
        ))

        // Barra de Teclado: Apagar | Teclado | Enter
        root.addView(createRow(
            createBtn("⌫ APAGAR", "#424242") { sendKey(0x2A) },
            createBtn("TECLADO", "#2E7D32") { showKeyboardDialog() },
            createBtn("ENTER", "#424242") { sendKey(0x28) }
        ))

        setContentView(root)
    }

    private fun createRow(vararg buttons: Button): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 12)
            buttons.forEach { addView(it) }
        }
    }

    private fun createBtn(label: String, bgColor: String = "#2A2A2A", action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(bgColor))
            textSize = 13f
            val params = LinearLayout.LayoutParams(240, 150).apply {
                setMargins(10, 10, 10, 10)
            }
            layoutParams = params
            setOnClickListener { action() }
        }
    }

    private fun showKeyboardDialog() {
        if (connectedHost == null) {
            Toast.makeText(this, "Conecte a um dispositivo em CONECTAR BT primeiro", Toast.LENGTH_SHORT).show()
            return
        }

        val input = EditText(this).apply {
            hint = "Digite o texto para enviar..."
            setSingleLine(true)
        }

        AlertDialog.Builder(this)
            .setTitle("Teclado Bluetooth")
            .setView(input)
            .setPositiveButton("Enviar") { _, _ ->
                sendText(input.text.toString())
            }
            .setNeutralButton("Enviar + Enter") { _, _ ->
                sendText(input.text.toString(), sendEnter = true)
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun sendText(text: String, sendEnter: Boolean = false) {
        if (text.isEmpty() && !sendEnter) return
        val host = connectedHost ?: run {
            Toast.makeText(this, "Conecte a um dispositivo em CONECTAR BT", Toast.LENGTH_SHORT).show()
            return
        }

        Thread {
            for (ch in text) {
                val (modifier, keyCode) = charToHid(ch)
                if (keyCode != 0) {
                    val press = byteArrayOf(modifier.toByte(), 0x00, keyCode.toByte())
                    val release = byteArrayOf(0x00, 0x00, 0x00)
                    hidDevice?.sendReport(host, 1, press)
                    Thread.sleep(40)
                    hidDevice?.sendReport(host, 1, release)
                    Thread.sleep(60)
                }
            }
            if (sendEnter) {
                val pressEnter = byteArrayOf(0x00, 0x00, 0x28)
                val releaseEnter = byteArrayOf(0x00, 0x00, 0x00)
                hidDevice?.sendReport(host, 1, pressEnter)
                Thread.sleep(40)
                hidDevice?.sendReport(host, 1, releaseEnter)
            }
        }.start()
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
            // Se o sistema bloquear o serviço em segundo plano, o app continua abrindo normalmente
        }

        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = manager.adapter
        if (bluetoothAdapter == null || !bluetoothAdapter!!.isEnabled) {
            statusText.text = "Ative o Bluetooth do celular!"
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
                runOnUiThread {
                    statusText.text = if (registered) {
                        "Pronto! Toque em CONECTAR BT para escolher a TV."
                    } else {
                        "Falha ao registrar HID"
                    }
                }
            }

            override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                runOnUiThread {
                    when (state) {
                        BluetoothProfile.STATE_CONNECTED -> {
                            connectedHost = device
                            statusText.text = "Conectado a: ${device?.name ?: "Dispositivo"}"
                        }
                        BluetoothProfile.STATE_CONNECTING -> {
                            statusText.text = "Conectando a: ${device?.name ?: "Dispositivo"}..."
                        }
                        BluetoothProfile.STATE_DISCONNECTED -> {
                            connectedHost = null
                            statusText.text = "Desconectado"
                        }
                    }
                }
            }
        }

        hidDevice?.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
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
                statusText.text = "Tentando conectar em ${device.name ?: device.address}..."
                val ok = hidDevice?.connect(device) ?: false
                if (!ok) {
                    Toast.makeText(this, "Não foi possível iniciar conexão com este dispositivo.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun disconnectHost() {
        val host = connectedHost ?: return
        hidDevice?.disconnect(host)
    }

    @SuppressLint("MissingPermission")
    private fun sendKey(keyCode: Int, modifier: Int = 0) {
        val host = connectedHost ?: run {
            Toast.makeText(this, "Conecte a um dispositivo em CONECTAR BT", Toast.LENGTH_SHORT).show()
            return
        }
        val press = byteArrayOf(modifier.toByte(), 0x00, keyCode.toByte())
        val release = byteArrayOf(0x00, 0x00, 0x00)
        hidDevice?.sendReport(host, 1, press)
        hidDevice?.sendReport(host, 1, release)
    }

    @SuppressLint("MissingPermission")
    private fun sendConsumer(usageCode: Int) {
        val host = connectedHost ?: run {
            Toast.makeText(this, "Conecte a um dispositivo em CONECTAR BT", Toast.LENGTH_SHORT).show()
            return
        }
        val press = byteArrayOf((usageCode and 0xFF).toByte(), ((usageCode shr 8) and 0xFF).toByte())
        val release = byteArrayOf(0x00, 0x00)
        hidDevice?.sendReport(host, 2, press)
        hidDevice?.sendReport(host, 2, release)
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        super.onDestroy()
    }
}
