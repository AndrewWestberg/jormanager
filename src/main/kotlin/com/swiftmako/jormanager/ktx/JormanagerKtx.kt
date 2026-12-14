package com.swiftmako.jormanager.ktx

import java.math.BigInteger
import org.springframework.security.crypto.codec.Hex
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborInteger

fun ignoreExceptions(block: () -> Unit) {
    try {
        block.invoke()
    } catch (ignored: Throwable) {
    }
}

inline fun <T> Iterable<T>.sumByBigInteger(selector: (T) -> BigInteger): BigInteger {
    var sum = BigInteger.ZERO
    for (element in this) {
        sum += selector(element)
    }
    return sum
}

fun CborArray.elementToLong(index: Int): Long = (this[index] as CborInteger).longValueExact()

fun CborArray.elementToInt(index: Int): Int = (this[index] as CborInteger).intValueExact()

fun CborArray.elementToBigInteger(index: Int): BigInteger = (this[index] as CborInteger).value

fun CborArray.elementToByteArray(index: Int): ByteArray = (this[index] as CborByteString).toByteArray()

fun CborArray.elementToHexString(index: Int): String = elementToByteArray(index).toHexString()

fun ByteArray.toHexString(): String = String(Hex.encode(this))

fun String.hexToByteArray(): ByteArray = Hex.decode(this)
