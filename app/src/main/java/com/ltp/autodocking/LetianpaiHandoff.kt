package com.ltp.autodocking

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Politely hands off /dev/ttyS5 between stock LTPMcuService and our AutoDocking APK
 * using the official ILetianpaiService.setMcuCommand("close_mcu" / "open_mcu", "").
 */
class LetianpaiHandoff(private val context: Context) {
    companion object {
        private const val TAG = "LetianpaiHandoff"
        private const val SERVICE_PKG = "com.renhejia.robot.letianpaiservice"
        private const val SERVICE_ACTION = "android.intent.action.LETIANPAI"
        private const val DESCRIPTOR = "com.renhejia.robot.letianpaiservice.ILetianpaiService"
        private const val TX_SET_MCU_COMMAND = 9 // TRANSACTION_setMcuCommand
    }

    @Volatile
    private var binder: IBinder? = null
    private var bound = false
    private var connectLatch = CountDownLatch(1)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "Connected to LetianpaiService: $name")
            binder = service
            connectLatch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Disconnected from LetianpaiService")
            binder = null
        }
    }

    fun bindAndWait(timeoutMs: Long = 3000L): Boolean {
        if (binder != null && binder!!.isBinderAlive) return true
        connectLatch = CountDownLatch(1)
        val intent = Intent(SERVICE_ACTION).apply {
            setPackage(SERVICE_PKG)
        }
        val ok = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Log.e(TAG, "bindService failed", e)
            false
        }
        if (!ok) {
            Log.e(TAG, "bindService returned false")
            return false
        }
        bound = true
        return connectLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && binder != null
    }

    fun setMcuCommand(command: String, data: String = ""): Boolean {
        val b = binder ?: run {
            Log.w(TAG, "setMcuCommand($command) skipped: not bound")
            return false
        }
        val parcelData = Parcel.obtain()
        val parcelReply = Parcel.obtain()
        return try {
            parcelData.writeInterfaceToken(DESCRIPTOR)
            parcelData.writeString(command)
            parcelData.writeString(data)
            val ok = b.transact(TX_SET_MCU_COMMAND, parcelData, parcelReply, 0)
            parcelReply.readException()
            Log.i(TAG, "setMcuCommand($command, $data) -> $ok")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "setMcuCommand($command) failed", e)
            false
        } finally {
            parcelData.recycle()
            parcelReply.recycle()
        }
    }

    fun requestReleaseSerial(): Boolean = setMcuCommand("close_mcu", "close_mcu")

    fun requestReclaimSerial(): Boolean = setMcuCommand("open_mcu", "open_mcu")

    fun unbind() {
        if (bound) {
            try {
                context.unbindService(connection)
            } catch (_: Exception) {
            }
            bound = false
        }
        binder = null
    }
}
