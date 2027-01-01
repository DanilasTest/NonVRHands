package com.joyconhands

import kotlin.math.PI

/** Разобранный стандартный full-отчёт Joy-Con (0x30) по USB. */
data class UsbParsedReport(
    val leftButtons: Set<InputButton>,
    val rightButtons: Set<InputButton>,
    val leftStickX: Float,
    val leftStickY: Float,
    val rightStickX: Float,
    val rightStickY: Float,
    val gyroSamples: List<V3>
)

/**
 * Протокол USB-OTG для Joy-Con (HID output report 0x01 + input report 0x30).
 * Чистый Kotlin — покрывается unit-тестами без Android.
 */
object JoyConUsbProtocol {
    const val REPORT_OUTPUT_SUBCMD = 0x01
    const val REPORT_INPUT_FULL = 0x30
    const val SUBCMD_SET_INPUT_MODE = 0x03
    const val SUBCMD_ENABLE_IMU = 0x40
    const val FULL_REPORT_MODE_60HZ = 0x30
    const val REPORT_SIZE = 64

    /** LSM6DS3 в Joy-Con: ±2000 dps, 0.070 dps/LSB. */
    const val GYRO_DPS_PER_LSB = 0.070f
    private val GYRO_RAD_PER_LSB = GYRO_DPS_PER_LSB * (PI.toFloat() / 180f)
    private val NEUTRAL_RUMBLE = intArrayOf(0x00, 0x01, 0x40, 0x40, 0x00, 0x01, 0x40, 0x40)

    fun buildSubcommandReport(
        packetCounter: Int,
        subcommand: Int,
        argument: Int = 0
    ): ByteArray {
        val buf = ByteArray(REPORT_SIZE)
        buf[0] = REPORT_OUTPUT_SUBCMD.toByte()
        buf[1] = (packetCounter and 0x0F).toByte()
        for (i in NEUTRAL_RUMBLE.indices) buf[2 + i] = NEUTRAL_RUMBLE[i].toByte()
        buf[10] = subcommand.toByte()
        buf[11] = argument.toByte()
        return buf
    }

    /**
     * Отчёты инициализации: включение IMU (0x40, арг 0x01) и полный режим
     * отчётов 60 Гц (0x03, арг 0x30).
     */
    fun enableImuReports(startCounter: Int): List<ByteArray> = listOf(
        buildSubcommandReport(startCounter, SUBCMD_ENABLE_IMU, 0x01),
        buildSubcommandReport(startCounter + 1, SUBCMD_SET_INPUT_MODE, FULL_REPORT_MODE_60HZ)
    )

    fun parseFullReport(bytes: ByteArray): UsbParsedReport? {
        if (bytes.size < 49) return null
        if ((bytes[0].toInt() and 0xFF) != REPORT_INPUT_FULL) return null

        val right = bytes[3].toInt() and 0xFF
        val shared = bytes[4].toInt() and 0xFF
        val left = bytes[5].toInt() and 0xFF

        val leftButtons = LinkedHashSet<InputButton>()
        if (left and 0x01 != 0) leftButtons.add(InputButton.DPAD_DOWN)
        if (left and 0x02 != 0) leftButtons.add(InputButton.DPAD_UP)
        if (left and 0x04 != 0) leftButtons.add(InputButton.DPAD_RIGHT)
        if (left and 0x08 != 0) leftButtons.add(InputButton.DPAD_LEFT)
        if (left and 0x40 != 0) leftButtons.add(InputButton.L1)
        if (left and 0x80 != 0) leftButtons.add(InputButton.ZL)
        if (shared and 0x08 != 0) leftButtons.add(InputButton.L3)

        val rightButtons = LinkedHashSet<InputButton>()
        if (right and 0x01 != 0) rightButtons.add(InputButton.Y)
        if (right and 0x02 != 0) rightButtons.add(InputButton.X)
        if (right and 0x04 != 0) rightButtons.add(InputButton.B)
        if (right and 0x08 != 0) rightButtons.add(InputButton.A)
        if (right and 0x40 != 0) rightButtons.add(InputButton.R1)
        if (right and 0x80 != 0) rightButtons.add(InputButton.ZR)
        if (shared and 0x04 != 0) rightButtons.add(InputButton.R3)

        val lx = stickX(bytes, 6)
        val ly = stickY(bytes, 6)
        val rx = stickX(bytes, 9)
        val ry = stickY(bytes, 9)

        val gyro = ArrayList<V3>(3)
        for (i in 0..2) {
            val gyroOffset = 13 + i * 12 + 6
            val gx = int16LE(bytes, gyroOffset) * GYRO_RAD_PER_LSB
            val gy = int16LE(bytes, gyroOffset + 2) * GYRO_RAD_PER_LSB
            val gz = int16LE(bytes, gyroOffset + 4) * GYRO_RAD_PER_LSB
            gyro.add(V3(gx, gy, gz))
        }
        return UsbParsedReport(
            leftButtons = leftButtons,
            rightButtons = rightButtons,
            leftStickX = lx,
            leftStickY = ly,
            rightStickX = rx,
            rightStickY = ry,
            gyroSamples = gyro
        )
    }

    private fun stickX(bytes: ByteArray, offset: Int): Float {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val raw = b0 or ((b1 and 0x0F) shl 8)
        return ((raw - 2048) / 2048f).coerceIn(-1f, 1f)
    }

    private fun stickY(bytes: ByteArray, offset: Int): Float {
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        val raw = ((b1 ushr 4) and 0x0F) or (b2 shl 4)
        return ((raw - 2048) / 2048f).coerceIn(-1f, 1f)
    }

    fun int16LE(bytes: ByteArray, offset: Int): Int {
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt()
        return (lo or (hi shl 8)).toShort().toInt()
    }
}
