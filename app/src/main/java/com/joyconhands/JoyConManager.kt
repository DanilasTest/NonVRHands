package com.joyconhands

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Ввод двух Joy-Con:
 * - кнопки/стики/крестовина через InputDevice (включая обход scanCode 544..547);
 * - IMU по Bluetooth через hid-nintendo SensorManager: сканируются ВСЕ InputDevice,
 *   потому что hid-nintendo создаёт два evdev-узла на один Joy-Con
 *   (кнопки/стики и IMU с INPUT_PROP_ACCELEROMETER);
 * - USB-OTG через [UsbJoyConManager];
 * - датчики смартфона НЕ используются вообще.
 */
class JoyConManager(
    context: Context,
    val input: HandInputState,
    private val scene: SceneController,
    private val onChanged: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val inputManager = appContext.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val usb = UsbJoyConManager(appContext, input, scene, onChanged)

    private val listener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshDevices()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshDevices()
        override fun onInputDeviceChanged(deviceId: Int) = refreshDevices()
    }

    private var running = false
    private var listenerRegistered = false

    // Индекс 0 = левая Joy-Con (-1), 1 = правая (+1).
    private val buttonDevice = arrayOfNulls<InputDevice>(2)
    private val imuDevice = arrayOfNulls<InputDevice>(2)
    private val sensorManager = arrayOfNulls<SensorManager>(2)
    private val gyroSensor = arrayOfNulls<Sensor>(2)
    private val gyroBound = BooleanArray(2)
    private val boundImuId = intArrayOf(-1, -1)

    var leftName: String? = null
        private set
    var rightName: String? = null
        private set

    /** Компактные строки для отладочного оверлея (все найденные InputDevice). */
    var debugDeviceLines: List<String> = emptyList()
        private set

    var lastLogLines: List<String> = emptyList()
        private set

    private val gyroListeners: Array<SensorEventListener> = Array(2) { idx ->
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val type = event.sensor.type
                if (type != Sensor.TYPE_GYROSCOPE && type != Sensor.TYPE_GYROSCOPE_UNCALIBRATED) return
                val side = if (idx == 0) -1 else 1
                // Значения Android gyroscope уже в рад/с.
                scene.onBluetoothGyro(side, event.timestamp, event.values[0], event.values[1], event.values[2])
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
    }

    fun start() {
        if (running) return
        running = true
        try {
            inputManager.registerInputDeviceListener(listener, null)
            listenerRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось зарегистрировать InputDeviceListener", t)
        }
        refreshDevices()
        usb.start()
        onChanged()
    }

    fun stop() {
        if (!running) return
        running = false
        if (listenerRegistered) {
            try {
                inputManager.unregisterInputDeviceListener(listener)
            } catch (_: Throwable) {}
            listenerRegistered = false
        }
        for (i in 0..1) {
            unbindImu(i)
            scene.setBluetoothGyroBound(if (i == 0) -1 else 1, false)
        }
        usb.stop()
        input.reset()
        onChanged()
    }

    private fun sideName(idx: Int) = if (idx == 0) "L" else "R"
    private fun sideValue(idx: Int) = if (idx == 0) -1 else 1

    // ------------------------------------------------------------
    // Поиск устройств Joy-Con и IMU
    // ------------------------------------------------------------
    private fun isGameSource(dev: InputDevice): Boolean {
        val s = dev.sources
        return (s and InputDevice.SOURCE_GAMEPAD) != 0 || (s and InputDevice.SOURCE_JOYSTICK) != 0
    }

    private fun sideFromName(name: String): Int {
        val n = name.lowercase()
        val hasL = n.contains("(l)") || n.contains("joy-con l") || n.contains("joycon l") ||
            n.contains(" left") || n.endsWith(" l") || n.contains("left joy") ||
            n.contains("imu l") || n.contains("nintendo switch left")
        val hasR = n.contains("(r)") || n.contains("joy-con r") || n.contains("joycon r") ||
            n.contains(" right") || n.endsWith(" r") || n.contains("right joy") ||
            n.contains("imu r") || n.contains("nintendo switch right")
        return when {
            hasL && !hasR -> -1
            hasR && !hasL -> 1
            else -> 0
        }
    }

    private fun sideFromIds(deviceId: Int, vendorId: Int, productId: Int, name: String): Int {
        var side = sideFromName(name)
        if (side == 0 && vendorId == NINTENDO_VID) {
            if (productId == 0x2006) side = -1
            else if (productId == 0x2007) side = 1
        }
        return side
    }

    private fun isJoyConCandidate(dev: InputDevice, lowerName: String, sensors: List<Sensor>): Boolean {
        val nameMatch = lowerName.contains("joy-con") || lowerName.contains("joycon") ||
            lowerName.contains("nintendo") || lowerName.contains("imu")
        val vendorMatch = dev.vendorId == NINTENDO_VID
        val sensorMatch = sensors.isNotEmpty() && (isGameSource(dev) || nameMatch || vendorMatch)
        return nameMatch || vendorMatch || sensorMatch || isGameSource(dev)
    }

    /**
     * Сканирует ВСЕ InputDevice.getDeviceIds(), логирует id/name/vendor/product/descriptor
     * и полный список сенсоров. IMU ищется среди всех узлов, а не только по deviceId
     * события кнопок (иначе на hid-nintendo IMU теряется).
     */
    fun refreshDevices() {
        val all = ArrayList<InputDevice>()
        val sensorsById = HashMap<Int, List<Sensor>>()
        val debug = ArrayList<String>()
        val logLines = ArrayList<String>()

        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                val sensors = try {
                    dev.sensorManager?.getSensorList(Sensor.TYPE_ALL) ?: emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
                all.add(dev)
                sensorsById[dev.id] = sensors
                val sensorDesc = sensors.joinToString(",") { "${it.name}(t=${it.type})" }
                val line = "input id=${dev.id} name='${dev.name}' vendor=${dev.vendorId} product=${dev.productId} " +
                    "desc=${dev.descriptor} sources=0x${Integer.toHexString(dev.sources)} sensors=[$sensorDesc]"
                logLines.add(line)
                Log.i(TAG, line)
                val shortName = (dev.name ?: "?").take(20)
                val sens = if (sensors.isEmpty()) "-" else sensors.joinToString("/") { it.type.toString() }
                debug.add("id=${dev.id} $shortName v=${dev.vendorId}/${dev.productId} s=$sens")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Ошибка сканирования InputDevice", t)
        }
        debugDeviceLines = debug.take(6)
        lastLogLines = logLines

        val newButton = arrayOfNulls<InputDevice>(2)
        val newImu = arrayOfNulls<InputDevice>(2)

        for (dev in all) {
            val sensors = sensorsById[dev.id] ?: emptyList()
            val lower = (dev.name ?: "").lowercase()
            if (!isJoyConCandidate(dev, lower, sensors)) continue

            val side = sideFromIds(dev.id, dev.vendorId, dev.productId, lower)
            val hasSensors = sensors.isNotEmpty()
            val hasGyro = sensors.any {
                it.type == Sensor.TYPE_GYROSCOPE || it.type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED
            }
            val nameMatch = lower.contains("joy-con") || lower.contains("joycon") ||
                lower.contains("nintendo") || lower.contains("imu")
            val isButtonNode = isGameSource(dev) || (!hasSensors && (nameMatch || dev.vendorId == NINTENDO_VID))
            val isImuNode = hasSensors && (hasGyro || nameMatch || dev.vendorId == NINTENDO_VID)

            if (side != 0) {
                val idx = if (side < 0) 0 else 1
                if (isButtonNode) {
                    val cur = newButton[idx]
                    if (cur == null || (isGameSource(dev) && !isGameSource(cur))) newButton[idx] = dev
                }
                if (isImuNode) {
                    val cur = newImu[idx]
                    val curHasGyro = cur?.let { d ->
                        sensorsById[d.id]?.any {
                            it.type == Sensor.TYPE_GYROSCOPE || it.type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED
                        } ?: false
                    } ?: false
                    if (cur == null || (hasGyro && !curHasGyro)) newImu[idx] = dev
                }
            } else {
                // Неопознанная сторона: подбираем свободный слот.
                val idx = (0..1).firstOrNull { i ->
                    (!isButtonNode || newButton[i] == null) && (!isImuNode || newImu[i] == null)
                } ?: continue
                if (isButtonNode) newButton[idx] = dev
                if (isImuNode) newImu[idx] = dev
            }
        }

        for (i in 0..1) {
            val oldB = buttonDevice[i]
            val newB = newButton[i]
            if (oldB?.id != newB?.id) {
                input.releaseSide(sideValue(i))
                if (newB != null) {
                    Log.i(TAG, "Кнопки ${sideName(i)}: id=${newB.id} '${newB.name}'")
                } else {
                    Log.i(TAG, "Кнопки ${sideName(i)}: отключены")
                }
            }
            buttonDevice[i] = newB

            val oldI = imuDevice[i]
            val newI = newImu[i]
            if (oldI?.id != newI?.id) {
                Log.i(TAG, "IMU ${sideName(i)}: id=${newI?.id} '${newI?.name}'")
            }
            imuDevice[i] = newI
            updateImuBinding(i)
        }

        leftName = buttonDevice[0]?.name ?: imuDevice[0]?.name
        rightName = buttonDevice[1]?.name ?: imuDevice[1]?.name

        // USB тоже проверяем при каждом обновлении (безопасно: повторный запрос не создаётся).
        if (running) usb.scan()
        onChanged()
    }

    private fun unbindImu(idx: Int) {
        val wasBound = gyroBound[idx]
        val sm = sensorManager[idx]
        if (sm != null) {
            try {
                sm.unregisterListener(gyroListeners[idx])
            } catch (_: Throwable) {}
        }
        sensorManager[idx] = null
        gyroSensor[idx] = null
        gyroBound[idx] = false
        boundImuId[idx] = -1
        if (wasBound) Log.i(TAG, "IMU ${sideName(idx)} отписан")
    }

    private fun updateImuBinding(idx: Int) {
        val side = sideValue(idx)
        val dev = imuDevice[idx]
        if (!running || dev == null) {
            unbindImu(idx)
            scene.setBluetoothGyroBound(side, false)
            return
        }
        if (gyroBound[idx] && boundImuId[idx] == dev.id) return

        unbindImu(idx)
        val sm = try {
            dev.sensorManager
        } catch (_: Throwable) {
            null
        }
        if (sm == null) {
            scene.setBluetoothGyroBound(side, false)
            Log.i(TAG, "IMU ${sideName(idx)}: sensorManager недоступен у id=${dev.id}")
            return
        }
        val all = try { sm.getSensorList(Sensor.TYPE_ALL) } catch (_: Throwable) { emptyList() }
        Log.i(TAG, "IMU ${sideName(idx)} id=${dev.id} '${dev.name}': sensors=" +
            all.joinToString(",") { "${it.name}(t=${it.type})" })
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?: sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
        if (gyro == null) {
            scene.setBluetoothGyroBound(side, false)
            Log.i(TAG, "IMU ${sideName(idx)}: гироскоп не найден")
            return
        }
        val ok = try {
            sm.registerListener(gyroListeners[idx], gyro, SensorManager.SENSOR_DELAY_GAME)
        } catch (t: Throwable) {
            Log.w(TAG, "IMU ${sideName(idx)}: registerListener error", t)
            false
        }
        if (ok) {
            sensorManager[idx] = sm
            gyroSensor[idx] = gyro
            gyroBound[idx] = true
            boundImuId[idx] = dev.id
            scene.setBluetoothGyroBound(side, true)
            Log.i(TAG, "IMU ${sideName(idx)} подключён: sensor='${gyro.name}' type=${gyro.type}")
        } else {
            scene.setBluetoothGyroBound(side, false)
            Log.i(TAG, "IMU ${sideName(idx)}: не удалось подписаться на гироскоп")
        }
    }

    // ------------------------------------------------------------
    // Кнопки, scanCode-обход, стики/крестовина
    // ------------------------------------------------------------
    private fun buttonForKey(keyCode: Int): InputButton? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> InputButton.A
        KeyEvent.KEYCODE_BUTTON_B -> InputButton.B
        KeyEvent.KEYCODE_BUTTON_X -> InputButton.X
        KeyEvent.KEYCODE_BUTTON_Y -> InputButton.Y
        KeyEvent.KEYCODE_DPAD_UP -> InputButton.DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> InputButton.DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> InputButton.DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> InputButton.DPAD_RIGHT
        KeyEvent.KEYCODE_BUTTON_L1 -> InputButton.L1
        KeyEvent.KEYCODE_BUTTON_R1 -> InputButton.R1
        KeyEvent.KEYCODE_BUTTON_L2 -> InputButton.ZL
        KeyEvent.KEYCODE_BUTTON_R2 -> InputButton.ZR
        KeyEvent.KEYCODE_BUTTON_THUMBL -> InputButton.L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> InputButton.R3
        else -> null
    }

    private fun isRelevantDevice(dev: InputDevice): Boolean {
        if (isGameSource(dev)) return true
        if (dev.vendorId == NINTENDO_VID) return true
        val n = (dev.name ?: "").lowercase()
        return n.contains("joy") || n.contains("nintendo") || n.contains("imu")
    }

    private fun resolveSide(deviceId: Int, dev: InputDevice?): Int {
        if (buttonDevice[0]?.id == deviceId || imuDevice[0]?.id == deviceId) return -1
        if (buttonDevice[1]?.id == deviceId || imuDevice[1]?.id == deviceId) return 1
        refreshDevices()
        if (buttonDevice[0]?.id == deviceId || imuDevice[0]?.id == deviceId) return -1
        if (buttonDevice[1]?.id == deviceId || imuDevice[1]?.id == deviceId) return 1
        return sideFromIds(deviceId, dev?.vendorId ?: 0, dev?.productId ?: 0, dev?.name ?: "")
    }

    /**
     * Обработка уже распознанного scanCode (используется из dispatchKeyEvent
     * при event.keyCode == KEYCODE_UNKNOWN).
     */
    fun handleMappedButton(event: KeyEvent, button: InputButton): Boolean {
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        val dev = event.device ?: return false
        if (!isRelevantDevice(dev)) return false
        val side = resolveSide(event.deviceId, dev)
        if (side == 0) return false
        input.press(side, button, action == KeyEvent.ACTION_DOWN)
        onChanged()
        return true
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        val dev = event.device ?: return false
        if (!isRelevantDevice(dev)) return false
        val side = resolveSide(event.deviceId, dev)
        if (side == 0) return false
        val button = if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            scanCodeToButton(event.scanCode)
        } else {
            buttonForKey(event.keyCode)
        } ?: return false
        input.press(side, button, action == KeyEvent.ACTION_DOWN)
        onChanged()
        return true
    }

    fun handleMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE && event.action != MotionEvent.ACTION_DOWN) return false
        val dev = event.device ?: return false
        if (!isRelevantDevice(dev)) return false
        val side = resolveSide(event.deviceId, dev)
        if (side == 0) return false
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val sx = deadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val sy = deadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        input.updateAxes(side, hx, hy, sx, sy)
        onChanged()
        return true
    }

    private fun deadzone(v: Float): Float = if (abs(v) < 0.18f) 0f else v

    fun usbStatusLine(): String = usb.statusLine()

    fun isConnected(side: Int): Boolean =
        if (side < 0) leftName != null || usb.isConnected(0)
        else rightName != null || usb.isConnected(1)

    companion object {
        private const val TAG = "JoyConManager"
        private const val NINTENDO_VID = 0x057E
    }
}
