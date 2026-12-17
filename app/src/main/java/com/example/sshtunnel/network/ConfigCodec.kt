package com.example.sshtunnel.network

import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class ExportableProfile(
    val config: TunnelConfig,
    val expiryEpochMillis: Long? = null,
    val lockSshSettings: Boolean = false,
    val lockPayloadAndSni: Boolean = false
)

object ConfigCodec {
    private fun deriveKey(passphrase: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(passphrase.toByteArray(StandardCharsets.UTF_8))
        return SecretKeySpec(bytes, "AES")
    }

    fun exportEncrypted(profile: ExportableProfile, passphrase: String): String {
        val json = JSONObject().apply {
            put("sshHost", profile.config.sshHost)
            put("sshPort", profile.config.sshPort)
            put("sshUser", profile.config.sshUser)
            put("sshPassword", profile.config.sshPassword)
            put("tunnelMode", profile.config.tunnelMode.name)
            put("remoteProxy", profile.config.remoteProxy)
            put("sniHost", profile.config.sniHost)
            put("payload", profile.config.payload)
            put("primaryDns", profile.config.primaryDns)
            put("secondaryDns", profile.config.secondaryDns)
            put("expiryEpochMillis", profile.expiryEpochMillis ?: JSONObject.NULL)
            put("lockSshSettings", profile.lockSshSettings)
            put("lockPayloadAndSni", profile.lockPayloadAndSni)
        }.toString()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase))
        val iv = cipher.iv
        val encrypted = cipher.doFinal(json.toByteArray(StandardCharsets.UTF_8))

        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        return "TFSSH1:$ivB64:$ctB64"
    }

    fun importEncrypted(blob: String, passphrase: String, nowMillis: Long = System.currentTimeMillis()): ExportableProfile {
        val parts = blob.trim().split(":")
        require(parts.size == 3 && parts[0] == "TFSSH1") { "Invalid config file format" }

        val iv = Base64.decode(parts[1], Base64.DEFAULT)
        val ct = Base64.decode(parts[2], Base64.DEFAULT)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase), GCMParameterSpec(128, iv))
        val plainJson = String(cipher.doFinal(ct), StandardCharsets.UTF_8)

        val obj = JSONObject(plainJson)
        val expiry = if (obj.isNull("expiryEpochMillis")) null else obj.getLong("expiryEpochMillis")
        if (expiry != null && nowMillis > expiry) {
            throw IllegalStateException("Config profile has expired")
        }

        val modeName = obj.optString("tunnelMode", TunnelMode.DIRECT_SSH.name)
        val mode = runCatching { TunnelMode.valueOf(modeName) }.getOrDefault(TunnelMode.DIRECT_SSH)

        val cfg = TunnelConfig(
            sshHost = obj.optString("sshHost", ""),
            sshPort = obj.optInt("sshPort", 22),
            sshUser = obj.optString("sshUser", ""),
            sshPassword = obj.optString("sshPassword", ""),
            tunnelMode = mode,
            remoteProxy = obj.optString("remoteProxy", ""),
            sniHost = obj.optString("sniHost", ""),
            payload = obj.optString("payload", "CONNECT [host_port] [protocol][crlf]Host: [host][crlf][crlf]"),
            primaryDns = obj.optString("primaryDns", "8.8.8.8"),
            secondaryDns = obj.optString("secondaryDns", "1.1.1.1")
        )

        return ExportableProfile(
            config = cfg,
            expiryEpochMillis = expiry,
            lockSshSettings = obj.optBoolean("lockSshSettings", false),
            lockPayloadAndSni = obj.optBoolean("lockPayloadAndSni", false)
        )
    }
}
