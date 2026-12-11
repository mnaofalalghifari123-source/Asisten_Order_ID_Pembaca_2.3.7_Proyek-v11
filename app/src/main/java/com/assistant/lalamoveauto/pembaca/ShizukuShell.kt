package com.assistant.lalamoveauto.pembaca

/**
 * Satu pintu untuk perintah shell Shizuku yang masih dipakai v10 (2.3.6): gestur cadangan tap & swipe.
 * Shizuku sepenuhnya OPSIONAL — jalur utama gestur adalah dispatchGesture aksesibilitas.
 *
 * Ada dua implementasi:
 *  - [UserServiceShell]: proses UserService (app_process) lewat AIDL [IShizukuReaderService].
 *  - [DirectShell]: perintah dijalankan langsung oleh server Shizuku lewat
 *    `IShizukuService.newProcess` — tidak butuh app_process, sehingga tetap jalan di ROM Android 15
 *    yang memblokir/menggantung UserService.
 *
 * Semua metode bersifat blocking: panggil dari thread latar, jangan dari main thread.
 */
interface ShizukuShell {
    /** Label mode untuk UI, mis. "UserService IPC" atau "Direct Shell". */
    val modeName: String

    fun ping(): Boolean
    fun performTap(x: Int, y: Int): Boolean
    fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean
}

/** Mode IPC: memanggil proses UserService Shizuku (uid shell/root) lewat AIDL. */
class UserServiceShell(private val reader: IShizukuReaderService) : ShizukuShell {

    override val modeName: String = "UserService IPC"

    override fun ping(): Boolean {
        return try {
            reader.asBinder().isBinderAlive && reader.ping()
        } catch (_: Throwable) {
            false
        }
    }

    override fun performTap(x: Int, y: Int): Boolean {
        return try {
            reader.performTap(x, y)
        } catch (_: Throwable) {
            false
        }
    }

    override fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean {
        return try {
            reader.performSwipe(startX, startY, endX, endY, durationMs)
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Mode Direct Shell (Android 15): setiap perintah dijalankan sebagai proses anak server Shizuku
 * (uid 2000 shell / uid 0 root) melalui [ShizukuBridge.runDirectShellCommand].
 */
object DirectShell : ShizukuShell {

    private const val TAP_TIMEOUT_MS = 5_000L
    private const val SWIPE_TIMEOUT_MS = 6_000L

    override val modeName: String = "Direct Shell"

    override fun ping(): Boolean = ShizukuBridge.isShizukuAvailable() && ShizukuBridge.hasPermission()

    override fun performTap(x: Int, y: Int): Boolean {
        return ShizukuBridge.runDirectShellCommand(
            "input tap ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}",
            TAP_TIMEOUT_MS
        ).first == 0
    }

    override fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean {
        val safeDuration = durationMs.coerceIn(120, 1200)
        return ShizukuBridge.runDirectShellCommand(
            "input swipe ${startX.coerceAtLeast(0)} ${startY.coerceAtLeast(0)} " +
                "${endX.coerceAtLeast(0)} ${endY.coerceAtLeast(0)} $safeDuration",
            SWIPE_TIMEOUT_MS
        ).first == 0
    }
}
