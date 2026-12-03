package com.bytegif.sendchat.platform

import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual fun randomUuid(): String = UUID.randomUUID().toString()

private val secureRandom = SecureRandom()

actual fun secureRandomInt(bound: Int): Int = secureRandom.nextInt(bound)

actual class ThreadSafeMap<K, V> actual constructor() {
    private val map = ConcurrentHashMap<K, V>()

    actual operator fun get(key: K): V? = map[key]
    actual operator fun set(key: K, value: V) {
        if (key != null && value != null) {
            map[key] = value
        }
    }
    actual fun remove(key: K): V? = map.remove(key)
    actual fun values(): List<V> = map.values.toList()
    actual fun clear() = map.clear()
}
