package com.leo.bookself.services

import java.security.MessageDigest

object Hashing {
    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(value: String): String =
        sha256(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun sha256Hex(bytes: ByteArray): String =
        sha256(bytes).joinToString("") { "%02x".format(it) }
}
