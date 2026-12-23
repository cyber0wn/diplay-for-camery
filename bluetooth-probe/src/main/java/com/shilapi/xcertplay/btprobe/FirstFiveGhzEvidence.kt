package com.shilapi.xcertplay.btprobe

/** A warm 5GHz AP or a successful later band switch cannot prove first-activation success. */
internal object FirstFiveGhzEvidence {
    fun applied(receipt: String): Boolean = Regex("(?:^|\\s)state=APPLIED(?:\\s|$)").containsMatchIn(receipt)
    fun confirmed(receipt: String, frequencyMhz: Int?): Boolean = applied(receipt) &&
        frequencyMhz != null && frequencyMhz in 5160..5895 && (frequencyMhz-5000)%5==0
}
