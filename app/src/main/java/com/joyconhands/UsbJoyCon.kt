package com.joyconhands

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.abs

/**
 * Запасной путь IMU Joy-Con по USB-OTG (когда Bluetooth-IMU недоступен):
 * стандартный запрос разрешения UsbManager.requestPermission, затем output report 0x01
 * с subcommand 0x40 (enable IMU) и 0x03 0x30 (full report 60 Hz), чтение input report 0x30
 * и разбор сырого гироскопа (3 сэмпла по 5 мс в пакете).
 */
class UsbJoyConManager(
    private val context: Context,
    private val input: HandInputState,
    private val scene: SceneController,
    private val onChanged: () -> Unit
) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val handler = Handler(Looper.getMainLooper())
    private val requested = HashSet<String>()
    private val connections = arrayOfNulls<Connection>(2)
    private val status = arrayOf("—", "—")
    @Volatile private var running = false
    private var receiverRegistered = false

    private class Connection(
        val device: UsbDevice,
        val idx: Int,
        val connection: UsbDeviceConnection,
        val iface: UsbInterface,
        val inEp: UsbEndpoint,
        val outEp: UsbEndpoint
    ) {
        val deviceName: String get() = device.deviceName
        @Volatile var active = true
        var thread: Thread? = null
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                ACTION_USB_PERMISSION -> {
                    val dev = extractDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (dev != null) {
                        requested.remove(dev.deviceName)
                        if (granted) {
                            Log.i(TAG, "USB разрешение получено для ${dev.deviceName}")
                            connect(dev)
                        } else {
                            Log.i(TAG, "USB разрешение отклонено для ${dev.deviceName}")
                            setStatusForDevice(dev, "нет разрешения")
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scan()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val dev = extractDevice(intent)
                    if (dev != null) {
                        for (i in 0..1) {
                            if (connections[i]?.deviceName == dev.deviceName) disconnect(i)
                        }
                        requested.remove(dev.deviceName)
                    }
                }
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось зарегистрировать USB-приёмник", t)
        }
        scan()
    }

    fun stop() {
        if (!running) return
        running = false
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {}
            receiverRegistered = false
        }
        for (i in 0..1) disconnect(i)
        requested.clear()
    }

    fun statusLine(): String = "L=${status[0]} R=${status[1]}"

    fun isConnected(idx: Int): Boolean = connections[idx]?.active == true

    private fun extractDevice(intent: Intent): UsbDevice? {
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isJoyConUsb(dev: UsbDevice): Boolean {
        if (dev.vendorId == NINTENDO_VID) return true
        val name = ((dev.productName ?: "") + " " + dev.deviceName).lowercase()
        return name.contains("joy-con") || name.contains("joycon") || name.contains("nintendo")
    }

    private fun sideFromUsb(dev: UsbDevice): Int {
        val name = ((dev.productName ?: "") + " " + dev.deviceName).lowercase()
        val hasL = name.contains("(l)") || name.contains(" left") || name.contains("joy-con l")
        val hasR = name.contains("(r)") || name.contains(" right") || name.contains("joy-con r")
        if (hasL && !hasR) return -1
        if (hasR && !hasL) return 1
        return when (dev.productId) {
            0x2006 -> -1
            0x2007 -> 1
            else -> 0
        }
    }

    private fun sideValue(idx: Int) = if (idx == 0) -1 else 1
    private fun sideName(idx: Int) = if (idx == 0) "L" else "R"

    /** Проверяет подключённые USB-устройства и запрашивает разрешение для Joy-Con. */
    fun scan() {
        if (!running) return
        val devices = try {
            usbManager.deviceList.values.toList()
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось получить список USB-устройств", t)
            return
        }
        for (dev in devices) {
            if (!isJoyConUsb(dev)) continue
            val key = dev.deviceName
            if (usbManager.hasPermission(dev)) {
                val already = connections.any { it?.deviceName == key }
                if (!already) connect(dev)
            } else if (requested.add(key)) {
                try {
                    val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    val pi = PendingIntent.getBroadcast(context, key.hashCode(), intent, flags)
                    Log.i(TAG, "Запрос USB-разрешения для ${dev.deviceName} " +
                        "vid=${dev.vendorId} pid=${dev.productId}")
                    usbManager.requestPermission(dev, pi)
                } catch (t: Throwable) {
                    requested.remove(key)
                    Log.w(TAG, "Ошибка запроса USB-разрешения", t)
                }
            }
        }
    }

    private fun setStatusForDevice(dev: UsbDevice, text: String) {
        val side = sideFromUsb(dev)
        val idx = when {
            side < 0 -> 0
            side > 0 -> 1
            else -> 0
        }
        if (connections[idx] == null) status[idx] = text
    }

    private fun connect(dev: UsbDevice) {
        if (!running) return
        val side = sideFromUsb(dev)
        val idx = when {
            side < 0 -> 0
            side > 0 -> 1
            connections[0] == null -> 0
            else -> 1
        }
        if (connections[idx]?.deviceName == dev.deviceName) return
        disconnect(idx)

        val connection = try {
            usbManager.openDevice(dev)
        } catch (t: Throwable) {
            Log.w(TAG, "openDevice error", t)
            null
        }
        if (connection == null) {
            status[idx] = "нет доступа"
            Log.i(TAG, "USB ${sideName(idx)}: openDevice вернул null (нет разрешения/занято)")
            return
        }

        var bestIface: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        var bestScore = -1
        for (i in 0 until dev.interfaceCount) {
            val itf = dev.getInterface(i)
            var localIn: UsbEndpoint? = null
            var localOut: UsbEndpoint? = null
            var localScore = -1
            for (j in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(j)
                val typeScore = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_INT -> 2
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> 1
                    else -> 0
                }
                if (typeScore == 0) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    if (localIn == null || typeScore > localScore) {
                        localIn = ep
                        if (typeScore > localScore) localScore = typeScore
                    }
                } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                    if (localOut == null) localOut = ep
                }
            }
            if (localIn != null && localOut != null && localScore > bestScore) {
                bestScore = localScore
                bestIface = itf
                inEp = localIn
                outEp = localOut
            }
        }

        val chosenInterface = bestIface
        val chosenIn = inEp
        val chosenOut = outEp
        if (chosenInterface == null || chosenIn == null || chosenOut == null) {
            Log.i(TAG, "USB ${sideName(idx)}: HID endpoints не найдены")
            try { connection.close() } catch (_: Throwable) {}
            status[idx] = "нет HID"
            return
        }
        if (!connection.claimInterface(chosenInterface, true)) {
            Log.i(TAG, "USB ${sideName(idx)}: claimInterface не удался")
            try { connection.close() } catch (_: Throwable) {}
            status[idx] = "интерфейс занят"
            return
        }

        // Output report 0x01: 0x40 (enable IMU) и 0x03 0x30 (full mode 60 Hz).
        for (report in JoyConUsbProtocol.enableImuReports(0)) {
            val n = try {
                connection.bulkTransfer(chosenOut, report, report.size, 120)
            } catch (t: Throwable) {
                Log.w(TAG, "USB ${sideName(idx)}: ошибка отправки init-отчёта", t)
                -1
            }
            Log.i(TAG, "USB ${sideName(idx)} init subcmd=0x${report[10].toInt() and 0xFF} " +
                "arg=0x${report[11].toInt() and 0xFF} sent=$n")
        }

        val c = Connection(dev, idx, connection, chosenInterface, chosenIn, chosenOut)
        connections[idx] = c
        status[idx] = "подключён"
        scene.setUsbConnected(sideValue(idx), true)
        onChanged()

        val thread = Thread {
            val buf = ByteArray(JoyConUsbProtocol.REPORT_SIZE)
            while (c.active && running) {
                val n = try {
                    c.connection.bulkTransfer(c.inEp, buf, buf.size, 200)
                } catch (_: Throwable) {
                    -1
                }
                if (n > 0) {
                    val parsed = JoyConUsbProtocol.parseFullReport(buf.copyOf(n))
                    if (parsed != null) {
                        handler.post {
                            if (c.active && connections[c.idx] === c) applyParsed(c.idx, parsed)
                        }
                    }
                }
            }
        }
        c.thread = thread
        thread.name = "UsbJoyCon-${sideName(idx)}"
        thread.isDaemon = true
        thread.start()
        Log.i(TAG, "USB Joy-Con ${sideName(idx)} подключён: vid=${dev.vendorId} " +
            "pid=${dev.productId} in=0x${Integer.toHexString(chosenIn.address)} " +
            "out=0x${Integer.toHexString(chosenOut.address)}")
    }

    private fun applyParsed(idx: Int, parsed: UsbParsedReport) {
        val side = sideValue(idx)
        scene.onUsbGyroSamples(side, parsed.gyroSamples)
        val buttons = if (idx == 0) parsed.leftButtons else parsed.rightButtons
        for (b in InputButton.values()) input.press(side, b, buttons.contains(b))
        val rawX = if (idx == 0) parsed.leftStickX else parsed.rightStickX
        val rawY = if (idx == 0) parsed.leftStickY else parsed.rightStickY
        val sx = if (abs(rawX) < 0.18f) 0f else rawX
        // В протоколе Joy-Con вверх — положительный Y; в HandInputState вверх отрицательный.
        val sy = if (abs(rawY) < 0.18f) 0f else -rawY
        input.updateAxes(side, 0f, 0f, sx, sy)
        onChanged()
    }

    private fun disconnect(idx: Int) {
        val c = connections[idx] ?: return
        connections[idx] = null
        c.active = false
        try {
            c.connection.releaseInterface(c.iface)
        } catch (_: Throwable) {}
        try {
            c.connection.close()
        } catch (_: Throwable) {}
        scene.setUsbConnected(sideValue(idx), false)
        input.releaseSide(sideValue(idx))
        status[idx] = "—"
        Log.i(TAG, "USB Joy-Con ${sideName(idx)} отключён")
        onChanged()
    }

    companion object {
        private const val TAG = "UsbJoyCon"
        private const val ACTION_USB_PERMISSION = "com.joyconhands.USB_PERMISSION"
        private const val NINTENDO_VID = 0x057E
    }
}
