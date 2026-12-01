package io.github.vollero.outingradio

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class Ticket(val base: HttpUrl, val code: String, val token: String, val name: String, val host: Boolean) {
    fun request(path: String) = Request.Builder().url(base.newBuilder().encodedPath(path).build())
        .header("Authorization", "Bearer $token")
}

// Activity and service share ephemeral state on the main looper. Process death ends local participation.
internal object Outing {
    val main = Handler(Looper.getMainLooper())
    val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)
        .pingInterval(5, TimeUnit.SECONDS).followRedirects(false).build()
    var ticket: Ticket? = null
    var registering = false
    var active = false
    var muted = false
    var status = ""
    var listener: (() -> Unit)? = null
    fun update(message: String) { status = message; listener?.invoke() }

    fun register(address: String, code: String?, saveAddress: () -> Unit) {
        if (registering || ticket != null) return
        val base = address.trim().toHttpUrlOrNull()
        if (base == null || (base.scheme != "https" && base.host != "127.0.0.1") ||
            base.username.isNotEmpty() || base.password.isNotEmpty() ||
            base.encodedPath != "/" || base.query != null || base.fragment != null) {
            update("Enter the HTTPS relay address, including https://.")
            return
        }
        registering = true
        update("Connecting to relay…")
        val payload = JSONObject().apply { if (code != null) put("code", code) }
        val url = base.newBuilder().encodedPath(if (code == null) "/rooms" else "/join").build()
        val req = Request.Builder().url(url).post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = finish(null, "Relay unreachable. Check the address and connection.")
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        finish(null, when (it.code) {
                            404 -> "Invalid or expired outing code."
                            409 -> "This outing is full."
                            429 -> "Too many attempts. Try again in a minute."
                            else -> "Relay returned HTTP ${it.code}."
                        })
                        return
                    }
                    val result = runCatching {
                        val json = JSONObject(it.body!!.string())
                        Ticket(base, json.getString("code"), json.getString("token"), json.getString("name"), json.getBoolean("host"))
                    }.getOrNull()
                    finish(result, if (result == null) "Unexpected relay response." else "Connect your headset, then start listening.")
                }
            }
            private fun finish(result: Ticket?, message: String) {
                main.post { registering = false; ticket = result; if (result != null) saveAddress(); update(message) }
            }
        })
    }

    fun leave() {
        val previous = ticket
        ticket = null
        active = false
        muted = false
        update("You left the outing.")
        if (previous != null) http.newCall(previous.request("/member").delete().build()).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) { response.close() }
            override fun onFailure(call: Call, e: IOException) {
                main.post { if (ticket == null) update("Left locally. The relay will expire disconnected memberships.") }
            }
        })
    }
}
