package com.jamthrough

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var monitorSwitch: Switch
    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var monitorCard: View
    private lateinit var inputValue: TextView
    private lateinit var outputValue: TextView
    private lateinit var inputSpinner: Spinner
    private lateinit var outputSpinner: Spinner
    private lateinit var inputSeek: SeekBar
    private lateinit var outputSeek: SeekBar

    private var inputDevices = emptyList<MonitorController.Device>()
    private var outputDevices = emptyList<MonitorController.Device>()
    private var refreshing = false
    private var shownInput = 0
    private var shownOutput = 0
    private val listener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        MonitorController.init(this)

        monitorSwitch = findViewById(R.id.monitorSwitch)
        statusText = findViewById(R.id.status)
        statusDot = findViewById(R.id.statusDot)
        monitorCard = findViewById(R.id.monitorCard)
        inputValue = findViewById(R.id.inputValue)
        outputValue = findViewById(R.id.outputValue)
        inputSpinner = findViewById(R.id.inputDevice)
        outputSpinner = findViewById(R.id.outputDevice)
        inputSeek = findViewById(R.id.inputLevel)
        outputSeek = findViewById(R.id.outputLevel)
        inputSeek.max = (MonitorController.MAX_INPUT_LEVEL * 100).toInt()
        outputSeek.max = 100

        monitorSwitch.setOnCheckedChangeListener { _, checked ->
            if (!refreshing) MonitorController.setEnabled(checked)
        }
        // Selection callbacks also fire for programmatic changes, so only act on real changes.
        inputSpinner.onItemSelectedListener = deviceListener { position ->
            if (position != shownInput) MonitorController.selectInput(inputDevices.getOrNull(position - 1)?.key)
        }
        outputSpinner.onItemSelectedListener = deviceListener { position ->
            if (position != shownOutput) MonitorController.selectOutput(outputDevices.getOrNull(position - 1)?.key)
        }
        inputSeek.setOnSeekBarChangeListener(seekListener { MonitorController.setInputLevel(it / 100f) })
        outputSeek.setOnSeekBarChangeListener(seekListener { MonitorController.setOutputLevel(it / 100f) })
        findViewById<Button>(R.id.quit).setOnClickListener {
            MonitorService.stop(this)
            finishAndRemoveTask()
        }

        requestPermissions()
    }

    override fun onStart() {
        super.onStart()
        MonitorController.addListener(listener)
        refresh()
    }

    override fun onStop() {
        MonitorController.removeListener(listener)
        super.onStop()
    }

    private fun requestPermissions() {
        val missing = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) startMonitorService() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startMonitorService()
            MonitorController.apply()
        } else {
            refresh()
        }
    }

    private fun startMonitorService() = MonitorService.start(this)

    /** Updates every control from the controller without feeding the changes back. */
    private fun refresh() {
        refreshing = true
        monitorSwitch.isChecked = MonitorController.isEnabled
        statusText.text = if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            "Microphone permission needed. Allow it in the app settings."
        } else {
            MonitorController.status
        }

        val monitoring = NativeEngine.nativeIsRunning()
        statusText.setTextColor(getColor(if (monitoring) R.color.accent else R.color.text_secondary))
        statusDot.setBackgroundResource(if (monitoring) R.drawable.dot_on else R.drawable.dot_off)
        monitorCard.setBackgroundResource(if (monitoring) R.drawable.bg_card_active else R.drawable.bg_card)

        inputDevices = MonitorController.inputDevices()
        outputDevices = MonitorController.outputDevices()
        shownInput = fill(inputSpinner, inputDevices, MonitorController.selectedInput())
        shownOutput = fill(outputSpinner, outputDevices, MonitorController.selectedOutput())

        if (!inputSeek.isPressed) inputSeek.progress = (MonitorController.inputLevel * 100).toInt()
        if (!outputSeek.isPressed) outputSeek.progress = (MonitorController.outputLevel * 100).toInt()
        showValues()
        refreshing = false
    }

    private fun showValues() {
        inputValue.text = String.format(Locale.US, "%.1f×", inputSeek.progress / 100f)
        outputValue.text = "${outputSeek.progress}%"
    }

    private fun fill(spinner: Spinner, devices: List<MonitorController.Device>, selected: String?): Int {
        val names = listOf("System Default") + devices.map { it.name }
        // Replacing the adapter would close an open dropdown, so only do it when the list changed.
        if (spinner.tag != names) {
            spinner.tag = names
            val adapter = ArrayAdapter(this, R.layout.spinner_item, names)
            adapter.setDropDownViewResource(R.layout.spinner_dropdown_item)
            spinner.adapter = adapter
        }
        val position = devices.indexOfFirst { it.key == selected } + 1
        if (spinner.selectedItemPosition != position) spinner.setSelection(position)
        return position
    }

    private fun deviceListener(onSelected: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelected(position)

        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun seekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
            showValues()
        }

        override fun onStartTrackingTouch(seekBar: SeekBar) {}
        override fun onStopTrackingTouch(seekBar: SeekBar) {}
    }
}
