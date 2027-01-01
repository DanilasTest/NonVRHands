package com.joyconhands

import kotlin.math.abs

/** Источник вращения удерживаемого предмета в порядке приоритета. */
enum class RotationSource(val label: String) {
    BLUETOOTH_GYRO("BT IMU"),
    USB_GYRO("USB IMU"),
    PALM_FALLBACK("камера")
}

object RotationPriority {
    fun choose(bluetoothAvailable: Boolean, usbAvailable: Boolean): RotationSource = when {
        bluetoothAvailable -> RotationSource.BLUETOOTH_GYRO
        usbAvailable -> RotationSource.USB_GYRO
        else -> RotationSource.PALM_FALLBACK
    }
}

/** Интегратор угловой скорости гироскопа Joy-Con (рад/с, локальные оси). */
class GyroTracker {
    var quat = Quat.ID
    var hasData = false
    private var lastTimestampNanos = 0L
    var deadzone = 0.015f

    fun updateGyro(timestampNanos: Long, wx: Float, wy: Float, wz: Float) {
        if (hasData && timestampNanos > lastTimestampNanos) {
            val dt = ((timestampNanos - lastTimestampNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            if (dt > 0f) {
                val w = V3(wx, wy, wz)
                if (w.len() >= deadzone) quat = quat.integrateLocal(w, dt)
            }
        }
        lastTimestampNanos = timestampNanos
        hasData = true
    }

    /** Сырой сэмпл USB-отчёта (три сэмпла по 5 мс в каждом HID-пакете). */
    fun applySample(angularVelocity: V3, dt: Float) {
        if (dt > 0f && angularVelocity.len() >= deadzone) {
            quat = quat.integrateLocal(angularVelocity, dt)
        }
        hasData = true
    }

    /** Сброс накопленного угла без потери признака активного источника. */
    fun resetAngle() {
        quat = Quat.ID
    }

    /** Полный сброс при отключении источника. */
    fun clear() {
        quat = Quat.ID
        hasData = false
        lastTimestampNanos = 0L
    }
}

/**
 * Цепочка вращения для одной руки:
 * 1) гироскоп Joy-Con по Bluetooth (hid-nintendo IMU);
 * 2) гироскоп Joy-Con по USB-OTG;
 * 3) ручная докрутка стиком/крестовиной (цветные маркеры дают только позицию).
 * Датчики смартфона не используются.
 */
class SideRotationChain {
    val bluetoothGyro = GyroTracker()
    val usbGyro = GyroTracker()

    var bluetoothSensorBound = false
        private set
    var usbConnected = false
        private set

    var palmQuat = Quat.ID
        private set
    private var palmRef = Quat.ID
    private var hasPalm = false
    private var palmRefInitialized = false
    var manualQuat = Quat.ID
        private set
    var manualRate = 2.4f

    fun activeSource(): RotationSource = RotationPriority.choose(
        bluetoothAvailable = bluetoothSensorBound && bluetoothGyro.hasData,
        usbAvailable = usbConnected && usbGyro.hasData
    )

    fun setPalm(quat: Quat) {
        palmQuat = quat.norm()
        hasPalm = true
        if (!palmRefInitialized) {
            palmRef = palmQuat
            palmRefInitialized = true
        }
    }

    fun setBluetoothBound(bound: Boolean) {
        bluetoothSensorBound = bound
        if (!bound) bluetoothGyro.clear()
    }

    fun setUsbConnected(connected: Boolean) {
        usbConnected = connected
        if (!connected) usbGyro.clear()
    }

    fun onBluetoothGyro(timestampNanos: Long, wx: Float, wy: Float, wz: Float) {
        bluetoothGyro.updateGyro(timestampNanos, wx, wy, wz)
    }

    fun onUsbGyroSamples(samples: List<V3>) {
        for (s in samples) usbGyro.applySample(s, 0.005f)
    }

    /** Ручная докрутка в фолбэке (стик или крестовина). */
    fun updateManual(dt: Float, stickX: Float, stickY: Float, hatX: Float, hatY: Float) {
        if (activeSource() != RotationSource.PALM_FALLBACK) return
        val sx = if (abs(stickX) > 0.25f) stickX else if (abs(hatX) > 0.5f) hatX else 0f
        val sy = if (abs(stickY) > 0.25f) stickY else if (abs(hatY) > 0.5f) hatY else 0f
        if (sx == 0f && sy == 0f) return
        val yaw = Quat.fromAxisAngle(V3.UP, -sx * manualRate * dt)
        val pitch = Quat.fromAxisAngle(V3.RIGHT, sy * manualRate * dt)
        manualQuat = yaw.mul(pitch).mul(manualQuat).norm()
    }

    /** Приращение поворота относительно центрального угла. */
    fun currentDelta(): Quat = when (activeSource()) {
        RotationSource.BLUETOOTH_GYRO -> bluetoothGyro.quat
        RotationSource.USB_GYRO -> usbGyro.quat
        RotationSource.PALM_FALLBACK -> {
            val palmDelta = if (hasPalm) palmQuat.mul(palmRef.conj()) else Quat.ID
            manualQuat.mul(palmDelta).norm()
        }
    }

    /** Кнопка сброса центрального угла: текущее положение становится нейтральным. */
    fun resetCenter() {
        bluetoothGyro.resetAngle()
        usbGyro.resetAngle()
        if (hasPalm) palmRef = palmQuat
        manualQuat = Quat.ID
    }
}
