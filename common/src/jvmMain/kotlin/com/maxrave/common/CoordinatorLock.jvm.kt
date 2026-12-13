package com.maxrave.common

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as jvmWithLock

internal actual class CoordinatorLock {
    private val delegate = ReentrantLock()

    actual fun <T> withLock(block: () -> T): T = delegate.jvmWithLock(block)
}
