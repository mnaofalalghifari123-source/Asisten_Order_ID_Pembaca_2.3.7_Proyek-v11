package com.assistant.lalamoveauto.pembaca;

// Kode transaksi ditulis eksplisit agar stabil antar versi.
// destroy() = 16777114 adalah konvensi resmi Shizuku: kode transaksi akhirnya
// FIRST_CALL_TRANSACTION + 16777114 = 16777115 (USER_SERVICE_TRANSACTION_destroy).
//
// v10 (2.3.6): hanya jalur gestur cadangan yang tersisa. Kode transaksi 2, 5, dan 7
// (milik metode baca layar versi lama) sudah dihapus dan sengaja tidak dipakai ulang.
interface IShizukuReaderService {
    void destroy() = 16777114;

    // Verifikasi proses shell benar-benar hidup dan merespons.
    boolean ping() = 1;

    // Gestur cadangan lewat perintah "input" (uid shell/root).
    boolean performTap(int x, int y) = 3;
    boolean performSwipe(int startX, int startY, int endX, int endY, int durationMs) = 4;

    // UID proses shell: 2000 = shell (ADB / Wireless debugging), 0 = root.
    int serviceUid() = 6;
}
