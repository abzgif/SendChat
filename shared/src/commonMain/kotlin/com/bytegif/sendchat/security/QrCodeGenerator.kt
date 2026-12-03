package com.bytegif.sendchat.security

expect object QrCodeGenerator {
    fun generateQrMatrix(content: String, size: Int = 256): Array<BooleanArray>
}
