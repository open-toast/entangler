package com.toasttab.entangler.analyzer.shared

import com.intellij.util.ui.EDT

/**
 * Let the thread exit after it registers so IntelliJ treats no live thread as the event dispatch thread. Without a registered
 * thread, concurrent analyses queue on AWT's JVM-wide locks.
 */
internal object EventThread {
    fun retire() {
        Thread.ofVirtual().name("retired-event-thread").start {
            try {
                EDT.updateEdt()
            } catch (failure: LinkageError) {
                System.err.println("entangler: analyses running at the same time will queue on AWT locks: $failure")
            }
        }.join()
    }
}
