package com.ltp.autodocking

object SerialPortNative {
    init {
        System.loadLibrary("ltpserial")
    }

    external fun openPort(path: String, baudRate: Int): Int
    external fun writeBytes(fd: Int, data: ByteArray): Int
    external fun readBytes(fd: Int, outBuf: ByteArray, timeoutMs: Int): Int
    external fun closePort(fd: Int)
}
