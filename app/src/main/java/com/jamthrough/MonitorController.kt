package com.jamthrough

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * All monitoring state. Everything runs on the main thread. The foreground service attaches the
 * controller (device callbacks, volume observer); the activity only reads state and changes settings.
 */
object MonitorController {
    private const val PREFS = "jamthrough"
    private const val KEY_ENABLED = "monitoringEnabled"
    private const val KEY_INPUT = "inputDevice"
    private const val KEY_OUTPUT = "outputDevice"
    private const val KEY_INPUT_LEVEL = "inputLevel"
    private const val KEY_OUTPUT_LEVEL = "outputLevel"

    /** 1.0 is the unmodified mic signal; the slider goes up to a 4x (+12 dB) boost. */
    const val MAX_INPUT_LEVEL = 4f

    private val usbTypes = setOf(
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
    )
    private val hiddenTypes = setOf(
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
        AudioDeviceInfo.TYPE_BUS,
        AudioDeviceInfo.TYPE_IP,
    )

    private lateinit var app: Context
    private lateinit var audio: AudioManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    private var initialized = false
    private var attached = false
    private var usbPresent = false
    private var restoreUntil = 0L
    private val restartWork = Runnable { apply() }
    private val pollWork = object : Runnable {
        override fun run() {
            if (attached && NativeEngine.nativeHasFailed()) apply()
            if (attached) handler.postDelayed(this, 1000)
        }
    }

    var status = "Off"
        private set

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        app = context.applicationContext
        audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        NativeEngine.nativeSetInputGain(inputLevel)
        if (!prefs.contains(KEY_OUTPUT_LEVEL)) prefs.edit().putFloat(KEY_OUTPUT_LEVEL, currentVolumeFraction()).apply()
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun notifyChanged() { listeners.toList().forEach { it() } }

    // MARK: - Lifecycle

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink && it.type in usbTypes }) restoreOutputLevel()
            devicesChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = devicesChanged()
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
            // Right after a USB device appears the system may briefly report its own level.
            if (SystemClock.uptimeMillis() > restoreUntil) {
                prefs.edit().putFloat(KEY_OUTPUT_LEVEL, currentVolumeFraction()).apply()
            }
            notifyChanged()
        }
    }

    /** Starts following devices. Monitor Input follows the presence of a USB audio device. */
    fun attach() {
        if (attached) return
        attached = true
        audio.registerAudioDeviceCallback(deviceCallback, handler)
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(volumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(volumeReceiver, filter)
        }
        usbPresent = usbDevicePresent()
        prefs.edit().putBoolean(KEY_ENABLED, usbPresent).apply()
        if (usbPresent) restoreOutputLevel()
        handler.postDelayed(pollWork, 1000)
        apply()
    }

    fun detach() {
        if (!attached) return
        attached = false
        handler.removeCallbacks(pollWork)
        handler.removeCallbacks(restartWork)
        audio.unregisterAudioDeviceCallback(deviceCallback)
        app.unregisterReceiver(volumeReceiver)
        NativeEngine.nativeStop()
        status = "Off"
        notifyChanged()
    }

    // MARK: - State

    val isEnabled: Boolean get() = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        apply()
    }

    val inputLevel: Float get() = prefs.getFloat(KEY_INPUT_LEVEL, 1f)

    fun setInputLevel(level: Float) {
        prefs.edit().putFloat(KEY_INPUT_LEVEL, level).apply()
        NativeEngine.nativeSetInputGain(level)
    }

    /** The media volume, which scales everything going to the output (music and mic). */
    val outputLevel: Float get() = currentVolumeFraction()

    fun setOutputLevel(level: Float) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max).toInt().coerceIn(0, max), 0)
        prefs.edit().putFloat(KEY_OUTPUT_LEVEL, level).apply()
    }

    private fun currentVolumeFraction(): Float {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    /** USB devices often come up at another volume; put back the level the user chose. */
    private fun restoreOutputLevel() {
        val saved = prefs.getFloat(KEY_OUTPUT_LEVEL, -1f)
        if (saved < 0) return
        restoreUntil = SystemClock.uptimeMillis() + 2000
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = (saved * max + 0.5f).toInt().coerceIn(0, max)
        for (delay in longArrayOf(0, 100, 300, 700)) {
            handler.postDelayed({ audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0) }, delay)
        }
    }

    // MARK: - Devices

    data class Device(val key: String, val name: String, val info: AudioDeviceInfo)

    fun inputDevices() = devices(AudioManager.GET_DEVICES_INPUTS)
    fun outputDevices() = devices(AudioManager.GET_DEVICES_OUTPUTS)

    private fun devices(flag: Int): List<Device> =
        audio.getDevices(flag).filter { it.type !in hiddenTypes }.map {
            Device(deviceKey(it), "${it.productName} (${typeName(it.type)})", it)
        }

    private fun deviceKey(info: AudioDeviceInfo) = "${info.type}:${info.productName}"

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in mic"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
        else -> "audio"
    }

    /** The key of the chosen device, or null for "System Default". */
    fun selectedInput(): String? = prefs.getString(KEY_INPUT, null)
    fun selectedOutput(): String? = prefs.getString(KEY_OUTPUT, null)

    fun selectInput(key: String?) = select(KEY_INPUT, key)
    fun selectOutput(key: String?) = select(KEY_OUTPUT, key)

    private fun select(prefKey: String, key: String?) {
        prefs.edit().apply { if (key == null) remove(prefKey) else putString(prefKey, key) }.apply()
        apply()
    }

    private fun usbDevicePresent() = audio.getDevices(AudioManager.GET_DEVICES_ALL).any { it.type in usbTypes }

    private fun devicesChanged() {
        val usb = usbDevicePresent()
        if (usb != usbPresent) {
            usbPresent = usb
            prefs.edit().putBoolean(KEY_ENABLED, usb).apply()
            handler.removeCallbacks(restartWork)
            apply()
        } else {
            handler.removeCallbacks(restartWork)
            handler.postDelayed(restartWork, 300)
        }
    }

    // MARK: - Engine

    fun hasMicPermission() =
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Starts or stops the engine so it matches the switch and the connected devices. */
    fun apply() {
        NativeEngine.nativeStop()
        status = when {
            !attached || !isEnabled -> if (attached && !usbPresent) "Off – waiting for a USB audio device" else "Off"
            !hasMicPermission() -> "Microphone permission needed"
            else -> {
                restoreOutputLevelIfUsbOutput()
                val input = selectedInput()?.let { key -> inputDevices().firstOrNull { it.key == key } }
                val output = selectedOutput()?.let { key -> outputDevices().firstOrNull { it.key == key } }
                val result = NativeEngine.nativeStart(input?.info?.id ?: 0, output?.info?.id ?: 0)
                if (result == 0) "Monitoring · ${NativeEngine.nativeInfo()}" else "Could not start audio (error $result)"
            }
        }
        notifyChanged()
    }

    private fun restoreOutputLevelIfUsbOutput() {
        if (audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in usbTypes }) restoreOutputLevel()
    }
}
