package com.toasttab.entangler.regression

internal class Checks(
    private val print: (String) -> Unit
) {
    private var failed = 0

    fun expect(held: Boolean, what: String, detail: Any? = ""): Boolean {
        print("${if (held) "ok  " else "FAIL"}  $what")
        if (!held) {
            failed++
            detail.toString().trimEnd().split("\n").take(DETAIL_LINES).forEach { print("        " + it.take(DETAIL_WIDTH)) }
        }
        return held
    }

    fun finish(): Int {
        print(if (failed == 0) "all held" else "$failed did not hold")
        return if (failed == 0) 0 else 1
    }
}

private const val DETAIL_LINES = 12
private const val DETAIL_WIDTH = 200
