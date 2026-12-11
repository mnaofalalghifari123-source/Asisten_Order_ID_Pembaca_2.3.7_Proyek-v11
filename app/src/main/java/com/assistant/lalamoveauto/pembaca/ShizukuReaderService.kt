package com.assistant.lalamoveauto.pembaca

import android.os.Parcel
import android.os.Process
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Berjalan di proses UserService terpisah yang dijalankan Shizuku lewat app_process (uid 2000 / root).
 *
 * v10 (2.3.6): hanya menyediakan gestur cadangan (`input tap` / `input swipe`) bila dispatchGesture
 * aksesibilitas tidak tersedia. Semua fitur baca layar (uiautomator, screencap, warna ikon) sudah dihapus.
 *
 * PENTING untuk stabilitas di Android 15:
 * - Konstruktor publik TANPA argumen dan tanpa pekerjaan berat (tidak ada blok init, tidak ada field
 *   yang diinisialisasi saat kelas dimuat selain konstanta compile-time). Shizuku membuat objek ini
 *   lewat refleksi, sehingga konstruktor harus ringan agar binder segera dikirim balik.
 * - Tidak memakai Context / SharedPreferences / kelas UI aplikasi.
 */
class ShizukuReaderService constructor() : IShizukuReaderService.Stub() {

    companion object {
        // Kode transaksi destroy yang dikirim server Shizuku (FIRST_CALL_TRANSACTION + 16777114).
        private const val SHIZUKU_DESTROY_TRANSACTION = 16777115

        // Cadangan untuk server/varian lama.
        private const val SHIZUKU_DESTROY_TRANSACTION_LEGACY = 16777114

        private const val TAP_TIMEOUT_SECONDS = 5L
        private const val SWIPE_TIMEOUT_SECONDS = 6L
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == SHIZUKU_DESTROY_TRANSACTION || code == SHIZUKU_DESTROY_TRANSACTION_LEGACY) {
            destroy()
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun destroy() {
        exitProcess(0)
    }

    /** Selalu true: bila panggilan ini sampai, berarti proses shell hidup dan merespons. */
    override fun ping(): Boolean = true

    override fun serviceUid(): Int = Process.myUid()

    override fun performTap(x: Int, y: Int): Boolean {
        return try {
            runShell("input tap ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}", TAP_TIMEOUT_SECONDS) == 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun performSwipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int
    ): Boolean {
        return try {
            val safeDuration = durationMs.coerceIn(120, 1200)
            runShell(
                "input swipe ${startX.coerceAtLeast(0)} ${startY.coerceAtLeast(0)} " +
                    "${endX.coerceAtLeast(0)} ${endY.coerceAtLeast(0)} $safeDuration",
                SWIPE_TIMEOUT_SECONDS
            ) == 0
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Menjalankan perintah shell dengan batas waktu agar binder thread tidak pernah macet.
     * Mengembalikan exit code, atau null bila melewati batas waktu (proses dihentikan paksa).
     */
    private fun runShell(command: String, timeoutSeconds: Long): Int? {
        val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
        return try {
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                null
            } else {
                process.exitValue()
            }
        } finally {
            try {
                process.inputStream.close()
                process.errorStream.close()
                process.outputStream.close()
            } catch (_: Throwable) {
            }
        }
    }
}
