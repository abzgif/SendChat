package com.bytegif.sendchat.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970
import platform.posix.arc4random_uniform

actual fun currentTimeMillis(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

actual fun randomUuid(): String = NSUUID().UUIDString()

actual fun secureRandomInt(bound: Int): Int {
    if (bound <= 0) return 0
    return arc4random_uniform(bound.toUInt()).toInt()
}

actual class ThreadSafeMap<K, V> actual constructor() {
    private val lock = NSRecursiveLock()
    private val map = HashMap<K, V>()

    actual operator fun get(key: K): V? {
        lock.lock()
        return try {
            map[key]
        } finally {
            lock.unlock()
        }
    }

    actual operator fun set(key: K, value: V) {
        lock.lock()
        try {
            map[key] = value
        } finally {
            lock.unlock()
        }
    }

    actual fun remove(key: K): V? {
        lock.lock()
        return try {
            map.remove(key)
        } finally {
            lock.unlock()
        }
    }

    actual fun values(): List<V> {
        lock.lock()
        return try {
            map.values.toList()
        } finally {
            lock.unlock()
        }
    }

    actual fun clear() {
        lock.lock()
        try {
            map.clear()
        } finally {
            lock.unlock()
        }
    }
}
