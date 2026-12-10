package com.vvtool.vitremote

import android.content.Context
import android.util.Base64
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    init { if (sp.contains("pin")) sp.edit().remove("pin").apply() }

    var port: Int
        get() = sp.getInt("port", 8080)
        set(v) = sp.edit().putInt("port", v).apply()
    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    val accessToken: String
        get() = sp.getString("access_token", null) ?: newAccessToken()

    /** Persistent 256-bit capability token; share only with trusted controllers. */
    fun newAccessToken(): String {
        val bytes = ByteArray(32).also(SECURE_RANDOM::nextBytes)
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        sp.edit().putString("access_token", token).apply()
        return token
    }

    companion object {
        private val SECURE_RANDOM = SecureRandom()
        fun localIps(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .map { it.hostAddress ?: "" }
                .filter { it.isNotEmpty() }
        } catch (_: Exception) { emptyList() }
    }
}
