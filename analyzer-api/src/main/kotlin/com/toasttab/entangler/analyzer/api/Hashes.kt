package com.toasttab.entangler.analyzer.api

import java.security.MessageDigest
import java.util.HexFormat

/** Returns the SHA-256 hash of [text] encoded as UTF-8, in hexadecimal. */
fun sha256(text: String): String =
    sha256(text.toByteArray())

/** Returns the SHA-256 hash of [bytes] in hexadecimal. */
fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
