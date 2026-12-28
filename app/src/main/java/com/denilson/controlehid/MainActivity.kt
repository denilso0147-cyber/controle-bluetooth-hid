package com.denilson.controlehid

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.ConsumerIrManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private var adapter: BluetoothAdapter? = null
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var ir: ConsumerIrManager? = null
    private lateinit var status: TextView
    private lateinit var led: View
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("controle_hid_prefs", Context.MODE_PRIVATE) }
    private var statusColor = Color.rgb(255, 193, 7)

    private val descriptor = byteArrayOf(
        0x05,0x01,0x09,0x06,0xA1.toByte(),0x01,0x85.toByte(),0x01,
        0x05,0x07,0x19,0xE0.toByte(),0x29,0xE7.toByte(),0x15,0x00,0x25,0x01,
        0x75,0x01,0x95.toByte(),0x08,0x81.toByte(),0x02,
        0x95.toByte(),0x01,0x75,0x08,0x81.toByte(),0x01,
        0x95.toByte(),0x06,0x75,0x08,0x15,0x00,0x25,0x65,
        0x05,0x07,0x19,0x00,0x29,0x65,0x81.toByte(),0x00,0xC0.toByte(),
        0x05,0x0C,0x09,0x01,0xA1.toByte(),0x01,0x85.toByte(),0x02,
        0x15,0x00,0x26,0xFF.toByte(),0x03,0x19,0x00,0x2A,0xFF.toByte(),0x03,
        0x75,0x10,0x95.toByte(),0x01,0x81.toByte(),0x00,0xC0.toByte()
    )
    private val irPattern = intArrayOf(
        9000,4500,
        560,560,560,560,560,560,560,560,560,560,560,560,560,560,560,560,
        560,1690,560,1690,560,1690,560,1690,560,1690,560,1690,560,1690,560,1690,
        560,560,560,560,560,1690,560,560,560,1690,560,560,560,560,560,560,
        560,1690,560,1690,560,560,560,1690,560,560,560,1690,560,1690,560,1690,560
    )

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startBluetooth() else setStatus("Permissão Bluetooth negada", Color.RED)
    }
    private val enableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { startHid() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ir = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        buildUi()
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else startBluetooth()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(13,13,15)); isFillViewport = true }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(18,24,18,24); background = rounded("#1A1A1F", 34, "#343440")
        }
        status = TextView(this).apply { text = "Iniciando controle..."; textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        led = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(statusColor) }; layoutParams = LinearLayout.LayoutParams(12,12) }
        val statusRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(12,14,12,14); addView(led); addView(status, LinearLayout.LayoutParams(-2,-2).apply { leftMargin = 10 }) }
        panel.addView(statusRow, match())
        row(panel, btn("BT LISTA", "#1976D2") { showDevices() }, btn("RECONECTAR", "#343440") { reconnect() })
        row(panel, btn("POWER IR", "#C62828") { sendIr() }, btn("POWER BT", "#8E24AA") { consumer(0x0030) })
        val pad = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(8,10,8,10); background = rounded("#141418", 90, "#30303A") }
        row(pad, btn("▲", "#292933") { key(0x52) })
        row(pad, btn("◄", "#292933") { key(0x50) }, btn("OK", "#1E88E5") { key(0x28) }, btn("►", "#292933") { key(0x4F) })
        row(pad, btn("▼", "#292933") { key(0x51) })
        panel.addView(pad, LinearLayout.LayoutParams(-2,-2).apply { topMargin=14; bottomMargin=12 })
        row(panel, btn("↩ VOLTAR", "#343440") { consumer(0x0224) }, btn("⌂ HOME", "#343440") { consumer(0x0223) }, btn("☰ MENU", "#343440") { key(0x65) })
        row(panel, btn("« -10s", "#343440") { consumer(0x00B4) }, btn("⏯ PLAY", "#343440") { consumer(0x00CD) }, btn("+10s »", "#343440") { consumer(0x00B3) })
        row(panel, btn("VOL -", "#343440") { consumer(0x00EA) }, btn("MUDO", "#343440") { consumer(0x00E2) }, btn("VOL +", "#343440") { consumer(0x00E9) })
        row(panel, btn("⌫", "#5C3136") { key(0x2A) }, btn("⌨ TECLADO", "#2E7D32") { keyboard() }, btn("ENTER", "#343440") { key(0x28) })
        row(panel, btn("SAIR", "#6A2020", 210) { finish() })
        scroll.addView(panel, ScrollView.LayoutParams(-1,-2)); setContentView(scroll)
    }

    private fun match() = LinearLayout.LayoutParams(-1,-2)
    private fun rounded(color: String, radius: Int, stroke: String) = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = radius.toFloat(); setStroke(2, Color.parseColor(stroke)) }
    private fun row(parent: LinearLayout, vararg views: View) { val r = LinearLayout(this).apply { gravity=Gravity.CENTER; orientation=LinearLayout.HORIZONTAL }; views.forEach { r.addView(it) }; parent.addView(r, match()) }
    private fun btn(label: String, color: String, width: Int = 94, action: () -> Unit) = Button(this).apply {
        text=label; isAllCaps=false; textSize=12f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD
        background=rounded(color,22,"#454552"); layoutParams=LinearLayout.LayoutParams(width,50).apply { setMargins(4,5,4,5) }
        setOnClickListener { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); action() }
    }
    private fun setStatus(message: String, color: Int) { runOnUiThread { status.text=message; statusColor=color; (led.background as GradientDrawable).setColor(color) } }

    @SuppressLint("MissingPermission")
    private fun startBluetooth() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = manager.adapter
        if (adapter == null) { setStatus("Bluetooth não suportado", Color.RED); return }
        if (adapter?.isEnabled != true) { setStatus("Ative o Bluetooth do celular", statusColor); enableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); return }
        startHid()
    }

    @SuppressLint("MissingPermission")
    private fun startHid() {
        val a = adapter ?: return
        try {
            val service = Intent(this, HidKeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        } catch (_: Exception) { }
        a.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile != BluetoothProfile.HID_DEVICE || proxy !is BluetoothHidDevice) return
                hid = proxy
                val sdp = BluetoothHidDeviceAppSdpSettings("Controle Remoto TV", "Controle Bluetooth HID", "Denilson", BluetoothHidDevice.SUBCLASS1_COMBO, descriptor)
                val callback = object : BluetoothHidDevice.Callback() {
                    override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                        setStatus(if (registered) "Pronto! Selecione BT LISTA" else "Falha ao registrar HID", if (registered) statusColor else Color.RED)
                    }
                    override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                        when (state) {
                            BluetoothProfile.STATE_CONNECTED -> { host=device; device?.address?.let { prefs.edit().putString("last_device_address",it).apply() }; setStatus("Conectado: ${device?.name ?: "Dispositivo"}", Color.GREEN) }
                            BluetoothProfile.STATE_CONNECTING -> setStatus("Conectando...", statusColor)
                            BluetoothProfile.STATE_DISCONNECTED -> { host=null; setStatus("Desconectado", Color.RED) }
                        }
                    }
                }
                proxy.registerApp(sdp, null, null, Executor { command -> worker.execute(command) }, callback)
            }
            override fun onServiceDisconnected(profile: Int) { hid=null; host=null; setStatus("Serviço Bluetooth desconectado", Color.RED) }
        }, BluetoothProfile.HID_DEVICE)
    }

    @SuppressLint("MissingPermission")
    private fun showDevices() {
        val devices = adapter?.bondedDevices?.toList().orEmpty()
        if (devices.isEmpty()) { toast("Nenhum dispositivo pareado. Pareie primeiro nas configurações."); return }
        AlertDialog.Builder(this).setTitle("Escolha o dispositivo")
            .setItems(devices.map { "${it.name ?: "Sem nome"} (${it.address})" }.toTypedArray()) { _, which ->
                val device=devices[which]; prefs.edit().putString("last_device_address",device.address).apply()
                setStatus("Conectando a ${device.name ?: device.address}...", statusColor)
                if (hid?.connect(device) != true) toast("Não foi possível iniciar a conexão")
            }.setNegativeButton("Cancelar",null).show()
    }
    @SuppressLint("MissingPermission")
    private fun reconnect() {
        val address=prefs.getString("last_device_address",null) ?: run { toast("Nenhum dispositivo salvo"); return }
        val device=adapter?.bondedDevices?.firstOrNull { it.address==address } ?: run { toast("Dispositivo não está pareado"); return }
        setStatus("Reconectando...",statusColor); hid?.connect(device)
    }
    private fun toast(message: String) = Toast.makeText(this,message,Toast.LENGTH_SHORT).show()

    private fun keyboard() {
        if (host == null) { toast("Conecte primeiro em BT LISTA"); return }
        val edit=EditText(this).apply { hint="Digite aqui"; setSingleLine(true) }
        val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(28,12,28,4); addView(edit) }
        val dialog=AlertDialog.Builder(this).setTitle("Teclado Bluetooth").setView(box).setPositiveButton("Enviar") { _,_ -> sendText(edit.text.toString(), true) }.setNegativeButton("Fechar",null).create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show(); edit.requestFocus()
    }
    private fun normalize(c: Char): Char {
        if (c=='ç') return 'c'; if (c=='Ç') return 'C'
        return Normalizer.normalize(c.toString(), Normalizer.Form.NFD).replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").firstOrNull() ?: c
    }
    private fun charHid(c: Char): Pair<Int,Int> {
        val shift=0x02
        return when(c) {
            in 'a'..'z' -> 0 to (0x04+(c-'a')); in 'A'..'Z' -> shift to (0x04+(c-'A'))
            in '1'..'9' -> 0 to (0x1E+(c-'1')); '0' -> 0 to 0x27; ' ' -> 0 to 0x2C
            '\n' -> 0 to 0x28; '-' -> 0 to 0x2D; '_' -> shift to 0x2D; '=' -> 0 to 0x2E; '+' -> shift to 0x2E
            '.' -> 0 to 0x37; ',' -> 0 to 0x36; '/' -> 0 to 0x38; '?' -> shift to 0x38
            ':' -> shift to 0x33; ';' -> 0 to 0x33; '!' -> shift to 0x1E; '@' -> shift to 0x1F
            else -> 0 to 0
        }
    }
    private fun sendText(text: String, enter: Boolean) {
        val target=host ?: return
        worker.execute {
            text.forEach { raw -> val (mod,code)=charHid(normalize(raw)); if(code!=0) sendKeyboardReport(target,mod,code) }
            if (enter) sendKeyboardReport(target,0,0x28)
        }
    }
    private fun sendKeyboardReport(target: BluetoothDevice, modifier: Int, code: Int) {
        val data=byteArrayOf(modifier.toByte(),0,code.toByte(),0,0,0,0,0)
        val release=ByteArray(8)
        try { hid?.sendReport(target,1,data); Thread.sleep(25); hid?.sendReport(target,1,release); Thread.sleep(25) } catch (_: Exception) { }
    }
    private fun key(code: Int) {
        val target=host ?: run { toast("Conecte em BT LISTA primeiro"); return }
        worker.execute { sendKeyboardReport(target,0,code) }
    }
    private fun consumer(usage: Int) {
        val target=host ?: run { toast("Conecte em BT LISTA primeiro"); return }
        worker.execute { try { hid?.sendReport(target,2,byteArrayOf((usage and 255).toByte(),(usage shr 8).toByte())); Thread.sleep(25); hid?.sendReport(target,2,byteArrayOf(0,0)) } catch (_:Exception) { } }
    }
    private fun sendIr() {
        val manager=ir ?: (getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager)
        if(manager==null || !manager.hasIrEmitter()) { toast("Este celular não possui emissor infravermelho"); return }
        try { manager.transmit(38000,irPattern); toast("Sinal IR enviado") } catch(e:Exception) { toast("Falha no IR: ${e.message}") }
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if(host!=null && keyCode==KeyEvent.KEYCODE_VOLUME_UP) { consumer(0x00E9); return true }
        if(host!=null && keyCode==KeyEvent.KEYCODE_VOLUME_DOWN) { consumer(0x00EA); return true }
        return super.onKeyDown(keyCode,event)
    }
    override fun onDestroy() { worker.shutdownNow(); super.onDestroy() }
}
