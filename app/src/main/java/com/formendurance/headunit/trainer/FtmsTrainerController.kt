package com.formendurance.headunit.trainer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.UUID

/**
 * Direct BLE FTMS (Fitness Machine Service, 0x1826) Smart Trainer controller.
 * Lets the Pixel 3 directly control a Wahoo KICKR / Tacx / JetBlack smart trainer
 * in ERG mode (Target Power, op 0x05) or Sim mode (Indoor Bike Simulation, op 0x11)
 * even with no laptop or TV running.
 */
@SuppressLint("MissingPermission")
class FtmsTrainerController(private val context: Context) {
    companion object {
        val UUID_FTMS_SERVICE: UUID = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
        val UUID_FTMS_CONTROL_POINT: UUID = UUID.fromString("00002ad9-0000-1000-8000-00805f9b34fb")

        private const val OP_REQUEST_CONTROL: Byte = 0x00
        private const val OP_SET_TARGET_POWER: Byte = 0x05
        private const val OP_START_RESUME: Byte = 0x07
        private const val OP_SET_SIM_PARAMS: Byte = 0x11
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private var gatt: BluetoothGatt? = null
    private var controlChar: BluetoothGattCharacteristic? = null

    @Volatile var connected: Boolean = false; private set
    @Volatile var currentErgWatts: Int = 180; private set

    fun connect(address: String) {
        disconnect()
        val dev = adapter?.getRemoteDevice(address) ?: return
        gatt = dev.connectGatt(context, true, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        runCatching { gatt?.close() }
        gatt = null
        controlChar = null
        connected = false
    }

    fun setErgWatts(watts: Int) {
        val clamped = watts.coerceIn(30, 2000)
        currentErgWatts = clamped
        val payload = byteArrayOf(
            OP_SET_TARGET_POWER,
            (clamped and 0xFF).toByte(),
            ((clamped shr 8) and 0xFF).toByte()
        )
        writeControl(payload)
    }

    fun setSimGrade(gradePercent: Double) {
        // FTMS 0x11: [op][windSpeed:i16][grade*100:i16][crr:u8][cw:u8]
        val g100 = (gradePercent.coerceIn(-20.0, 25.0) * 100.0).toInt()
        val payload = byteArrayOf(
            OP_SET_SIM_PARAMS,
            0x00, 0x00,
            (g100 and 0xFF).toByte(),
            ((g100 shr 8) and 0xFF).toByte(),
            40, // Crr = 0.0040
            51  // Cw = 0.51 kg/m
        )
        writeControl(payload)
    }

    private fun writeControl(bytes: ByteArray) {
        val g = gatt ?: return
        val ch = controlChar ?: return
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        ch.value = bytes
        @Suppress("DEPRECATION")
        g.writeCharacteristic(ch)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                controlChar = null
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            controlChar = gatt.getService(UUID_FTMS_SERVICE)?.getCharacteristic(UUID_FTMS_CONTROL_POINT)
            connected = controlChar != null
            if (connected) {
                writeControl(byteArrayOf(OP_REQUEST_CONTROL))
                writeControl(byteArrayOf(OP_START_RESUME))
            }
        }
    }
}
