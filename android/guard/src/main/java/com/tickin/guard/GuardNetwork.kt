package com.tickin.guard

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class GuardSession(
    var hostIp: String,
    val username: String,
    val password: String,
    val deviceId: String,
    var hostToken: String?,
    var cloudToken: String?,
    val staffId: String?,
    val displayName: String?,
    var hostId: String?
) {
    fun toJson() = JSONObject()
        .put("host_ip", hostIp)
        .put("username", username)
        .put("password", password)
        .put("device_id", deviceId)
        .put("host_token", hostToken)
        .put("cloud_token", cloudToken)
        .put("staff_id", staffId)
        .put("display_name", displayName)
        .put("host_id", hostId)

    companion object {
        fun fromJson(json: JSONObject) = GuardSession(
            hostIp = json.optString("host_ip"),
            username = json.optString("username"),
            password = json.optString("password"),
            deviceId = json.optString("device_id"),
            hostToken = json.nullableString("host_token"),
            cloudToken = json.nullableString("cloud_token"),
            staffId = json.nullableString("staff_id"),
            displayName = json.nullableString("display_name"),
            hostId = json.nullableString("host_id")
        )
    }
}

private fun JSONObject.nullableString(name: String): String? =
    opt(name)?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf(String::isNotBlank)

object GuardSessionStore {
    private const val PREFERENCES = "guard_secure_session"
    private const val SESSION_KEY = "session"
    private const val KEY_ALIAS = "tickin-guard-session-v1"
    private const val IV_BYTES = 12

    fun load(context: Context): GuardSession? {
        val encoded = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(SESSION_KEY, null) ?: return null
        val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
        check(encrypted.size > IV_BYTES) { "Saved guard session is corrupt. Sign in again." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, encrypted.copyOfRange(0, IV_BYTES))
        )
        val cleartext = cipher.doFinal(encrypted.copyOfRange(IV_BYTES, encrypted.size))
        return GuardSession.fromJson(JSONObject(String(cleartext, StandardCharsets.UTF_8)))
    }

    fun save(context: Context, session: GuardSession) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(session.toJson().toString().toByteArray(StandardCharsets.UTF_8))
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(SESSION_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing != null) return existing as? SecretKey ?: error("Guard encryption key is invalid.")
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}

class GuardHttpException(val status: Int, val code: String) : IllegalStateException(code)

object GuardNetwork {
    fun gatewayAddress(context: Context): String? =
        wifiNetwork(context)?.let { network ->
            val linkProperties = (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                .getLinkProperties(network)
            linkProperties?.routes?.firstOrNull { route ->
                route.gateway?.hostAddress?.contains(':') == false
            }?.gateway?.hostAddress
        }
    fun discoverHostIp(context: Context, timeoutMs: Long = 4_000L): String? {
        val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val latch = java.util.concurrent.CountDownLatch(1)
        var found: String? = null
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) { latch.countDown() }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceType == "_dinnergate._tcp.") {
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val address = serviceInfo.host?.hostAddress
                            if (!address.isNullOrBlank()) found = address
                            latch.countDown()
                        }
                    })
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        return try {
            manager.discoverServices("_dinnergate._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            found
        } catch (_: Exception) {
            null
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }
    fun host(
        context: Context,
        hostIp: String,
        path: String,
        body: JSONObject? = null,
        token: String? = null,
        connectTimeout: Int = 800,
        readTimeout: Int = 700
    ): JSONObject {
        require(hostIp.matches(Regex("""(?:\d{1,3}\.){3}\d{1,3}""")) &&
            hostIp.split('.').all { it.toIntOrNull() in 0..255 }
        ) { "Enter a valid host IPv4 address." }
        return request(
            context,
            "http://$hostIp:$HOST_PORT$path",
            body,
            token,
            connectTimeout,
            readTimeout,
            wifiNetwork(context)
        )
    }

    fun cloudRpc(
        context: Context,
        path: String,
        body: JSONObject,
        token: String? = null
    ): JSONObject {
        val base = BuildConfig.SUPABASE_URL.trimEnd('/')
        check(base.startsWith("https://") && BuildConfig.SUPABASE_PUBLISHABLE_KEY.isNotBlank()) {
            "Cloud fallback is not configured in this build."
        }
        return request(
            context,
            "$base/rest/v1/rpc/$path",
            body,
            token,
            CLOUD_TIMEOUT_MS,
            CLOUD_TIMEOUT_MS,
            validatedNetwork(context)
        ).also {
            if (it.optBoolean("ok").not() && it.has("error")) {
                throw GuardHttpException(200, it.optString("error"))
            }
        }
    }

    private fun request(
        context: Context,
        url: String,
        body: JSONObject?,
        token: String?,
        connectTimeout: Int,
        readTimeout: Int,
        network: Network?
    ): JSONObject {
        val connection = (network?.openConnection(URL(url)) ?: URL(url).openConnection()) as HttpURLConnection
        connection.requestMethod = if (body == null) "GET" else "POST"
        connection.connectTimeout = connectTimeout
        connection.readTimeout = readTimeout
        connection.setRequestProperty("Accept", "application/json")
        if (url.startsWith("https://")) {
            connection.setRequestProperty("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
            connection.setRequestProperty(
                "Authorization",
                "Bearer ${token ?: BuildConfig.SUPABASE_PUBLISHABLE_KEY}"
            )
        } else if (token != null) {
            connection.setRequestProperty("Authorization", "Bearer $token")
        }

        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
        }
        try {
            if (body != null) {
                connection.outputStream.use {
                    it.write(body.toString().toByteArray(StandardCharsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = if (response.isBlank()) JSONObject() else JSONObject(response)
            if (status !in 200..299) {
                throw GuardHttpException(status, json.optString("error", "HTTP_$status"))
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiNetwork(context: Context): Network? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return manager.allNetworks.firstOrNull { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun validatedNetwork(context: Context): Network? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return manager.allNetworks.firstOrNull { network ->
            val capabilities = manager.getNetworkCapabilities(network)
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }

    private const val HOST_PORT = 8080
    private const val CLOUD_TIMEOUT_MS = 3_000
}

object GuardCircuitBreaker {
    fun shouldAttempt(context: Context, server: String): Boolean {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val failures = preferences.getInt("${server}_failures", 0)
        return failures < FAILURE_THRESHOLD ||
            System.currentTimeMillis() >= preferences.getLong("${server}_next_probe", 0)
    }

    fun succeeded(context: Context, server: String) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .remove("${server}_failures")
            .remove("${server}_next_probe")
            .apply()
    }

    fun failed(context: Context, server: String) {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val failures = preferences.getInt("${server}_failures", 0) + 1
        preferences.edit()
            .putInt("${server}_failures", failures)
            .putLong(
                "${server}_next_probe",
                if (failures >= FAILURE_THRESHOLD) System.currentTimeMillis() + PROBE_INTERVAL_MS else 0
            )
            .apply()
    }

    private const val PREFERENCES = "guard_circuit_breakers"
    private const val FAILURE_THRESHOLD = 2
    private const val PROBE_INTERVAL_MS = 5_000L
}
