package io.github.vollero.outingradio

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private lateinit var body: LinearLayout
    private var address = ""
    private var code = ""
    private var pendingStart = false
    private val refresh = { render() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        address = savedInstanceState?.getString("address") ?: getPreferences(0).getString("relay", "").orEmpty()
        code = savedInstanceState?.getString("code").orEmpty()
        pendingStart = savedInstanceState?.getBoolean("pending") == true
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(245,248,244))
            addView(body)
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                setPadding(bars.left,bars.top,bars.right,bars.bottom)
                insets
            }
        })
        body.setPadding(dp(24),dp(32),dp(24),dp(24))
    }
    override fun onStart() { super.onStart(); Outing.listener = refresh; render() }
    override fun onStop() { Outing.listener = null; super.onStop() }
    override fun onSaveInstanceState(outState: Bundle) {
        rememberInputs(); outState.putString("address",address); outState.putString("code",code)
        outState.putBoolean("pending",pendingStart); super.onSaveInstanceState(outState)
    }
    private fun rememberInputs() {
        body.findViewWithTag<EditText>("relay")?.let { address = it.text.toString() }
        body.findViewWithTag<EditText>("code")?.let { code = it.text.toString() }
    }
    private fun label(value: String, size: Int = 17, bold: Boolean = false) {
        body.addView(TextView(this).apply {
            text = value; textSize = size.toFloat(); setTextColor(Color.rgb(24,52,43))
            if (bold) setTypeface(typeface,Typeface.BOLD)
            setPadding(0,dp(8),0,dp(8))
        })
    }
    private fun field(key: String, hintText: String, value: String) {
        body.addView(EditText(this).apply {
            tag = key; hint = hintText; contentDescription = hintText
            setSingleLine(); setText(value); isEnabled = !Outing.registering
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                (if (key == "relay") android.text.InputType.TYPE_TEXT_VARIATION_URI else android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        })
    }
    private fun button(title: String, action: () -> Unit) {
        body.addView(Button(this).apply {
            text = title; isAllCaps = false; isEnabled = !Outing.registering
            setOnClickListener { rememberInputs(); action() }
        },LinearLayout.LayoutParams(-1,dp(54)))
    }
    private fun render() {
        rememberInputs(); body.removeAllViews()
        val outing = Outing.ticket
        if (outing == null) {
            label("Outing Radio",32,true)
            label("During an active session, anyone in your outing can hear speech near your microphone. Use Mute for a private conversation.")
            field("relay","https://your-relay.example",address)
            button("Create outing") { register(null) }
            field("code","Outing code",code)
            button("Join with code") { if (code.isBlank()) Outing.update("Enter the code from your host.") else register(code.trim()) }
            if (Outing.status.isNotEmpty()) label(Outing.status)
        } else {
            label("Outing ${outing.code}",28,true)
            label(if (outing.host) "${outing.name} · Host · Share the code with your group" else outing.name)
            label(Outing.status,20,true)
            if (Outing.active) button(if (Outing.muted) "Unmute microphone" else "Mute microphone") { service("mute") }
            else button("Start listening") { requestStart() }
            button(if (outing.host) "End outing for everyone" else "Leave outing") {
                if (Outing.active) service("leave") else Outing.leave()
            }
        }
    }
    private fun register(invitation: String?) {
        val relay = address.trim()
        Outing.register(relay, invitation) { getPreferences(0).edit().putString("relay",relay).apply() }
    }
    private fun service(action: String) {
        val intent = Intent(this,RadioService::class.java).setAction(action)
        if (action == "listen") startForegroundService(intent) else startService(intent)
    }
    private fun requestStart() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) service("listen") else {
            pendingStart = true
            requestPermissions(missing.toTypedArray(),1)
        }
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code,perms,results)
        if (code == 1 && pendingStart) {
            pendingStart = false
            if (listOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.BLUETOOTH_CONNECT).all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            } && Outing.ticket != null) service("listen")
            else Outing.update("Allow microphone and Nearby devices access in Settings to use your headset.")
        }
    }
}
