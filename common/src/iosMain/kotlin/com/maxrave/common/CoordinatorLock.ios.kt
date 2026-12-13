package com.maxrave.common

import platform.Foundation.NSLock

internal actual class CoordinatorLock {
    private val delegate = NSLock()

    actual fun <T> withLock(block: () -> T): T {
        delegate.lock()
        return try {
            block()
        } finally {
            delegate.unlock()
        }
    }
}
