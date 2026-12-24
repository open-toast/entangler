package com.toasttab.entangler.engine

import java.util.concurrent.locks.LockSupport

internal class KeepWarm(private val nanos: Long) {
    @Volatile
    private var until = 0L
    private val thread = if (nanos > 0) Thread.ofPlatform().name("keep-warm").daemon(true).start(::run) else null

    fun touch() {
        if (thread != null) {
            until = System.nanoTime() + nanos
            LockSupport.unpark(thread)
        }
    }

    private fun run() {
        while (true) {
            if (System.nanoTime() < until) {
                Thread.onSpinWait()
            } else {
                LockSupport.park(this)
            }
        }
    }
}
