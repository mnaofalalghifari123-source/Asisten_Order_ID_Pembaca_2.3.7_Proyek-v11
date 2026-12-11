# Asisten Order ID Pembaca v2.3.7 (revisi v11) — Asisten Gestur Tap & Swipe

Aplikasi pendamping untuk **Lalamove Driver Indonesia** (`com.lalamove.global.driver.sea`) yang kini berfokus pada **otomasi gestur tap & swipe** dengan **kalibrasi posisi di layar**, tema gelap Aurora/Glow, dan **Floating Widget** ringkas.

- Package: `com.assistant.lalamoveauto.pembaca`
- minSdk 26 • targetSdk/compileSdk 35 (Android 15) • Kotlin 1.9.24 • AGP 8.7.3 • Gradle 8.9
- versionName `2.3.7` • versionCode `240`
- **Wajib:** izin Aksesibilitas + izin Overlay ("Tampilkan di atas aplikasi lain").
- **Opsional:** Shizuku. Aplikasi berjalan penuh tanpa Shizuku dan tanpa Opsi Pengembang.

## Perbaikan di v11 (2.3.7) — dari pengujian langsung Android 15 (Infinix XOS)
Tiga bug lapangan diperbaiki:

1. **Tombol/gestur tidak menggerakkan slider di dalam Lalamove.** Urutan eksekusi dibalik: bila **Shizuku terhubung**, gestur dijalankan lebih dulu lewat shell `input swipe` / `input tap` (uid 2000/root) yang menembus `accessibilityDataSensitive` Android 15; `dispatchGesture` kini hanya cadangan saat Shizuku tidak ada/gagal. Durasi geser bawaan dinaikkan ke **320 ms**. Geser otomatis tidak lagi dibatalkan saat status layar `UNKNOWN` (Android 15 sering menyembunyikan `rootInActiveWindow` Lalamove) — hanya dibatalkan bila aplikasi lain/keyboard/panel notifikasi **terbukti** di depan.
2. **Label tombol utama widget mengikuti mode.** Tombol cyan di pill kini: **Geser** (mode Geser) → geser instan; **Klik** (mode Klik) → klik instan `(tapX, tapY)`; **Klik+Geser** → klik lalu jeda lalu geser. Label mode pada chip (`GESER`/`KLIK`/`KLIK+GESER`) selalu terlihat; umpan balik `✓ OK`/`✗ GAGAL` muncul pada tombol aksi, bukan menimpa chip.
3. **Mode Klik kini berfungsi walau root Lalamove tak terbaca.** Klik tetap berjalan saat status `UNKNOWN` (berhenti hanya bila pindah ke aplikasi lain/keyboard). Bila Lalamove tidak mengirim event aksesibilitas, mode **Klik terus mengetuk** sesuai `tapIntervalMs` sampai Anda matikan sendiri (tidak lagi berhenti otomatis setelah 1 ketukan); mode **Klik+Geser** tetap lanjut menggeser tanpa konfirmasi. Tombol instan **Klik** dan **Klik+Geser** ditambahkan di widget.

## Kenapa v10 berubah total
Di Android 15 (Infinix XOS), Lalamove Driver memblokir seluruh pembacaan teks layar (`FLAG_SECURE` & `accessibilityDataSensitive`). Karena isi order tidak bisa dibaca, semua fitur baca layar dihapus bersih:

- File `ScreenOrderCheck.kt`, `PaymentClassifier.kt`, `PaymentColorScorer.kt`, `ServiceAndFleetClassifier.kt`, dan `ic_scan_text.xml`.
- OCR Google ML Kit (`com.google.mlkit:text-recognition`) dan semua screenshot (`screencap`), `uiautomator dump`, serta pembacaan warna ikon pembayaran di jalur Shizuku (AIDL, `ShizukuReaderService`, `ShizukuShell`).
- Filter tarif minimal, jarak jemput/antar, Orderan Searah, metode pembayaran, jenis layanan, jenis armada, log diagnostik, riwayat order dilewati, dan tombol "Tes Baca Layar".

Kunci pengaturan lama dibersihkan otomatis saat aplikasi pertama kali dibuka. **AUTO dimatikan sekali setelah pembaruan** agar Anda memeriksa/kalibrasi posisi dulu.

## Tiga mode aksi gestur
| Mode | Cara kerja |
| --- | --- |
| **Geser Otomatis (Saat Detail Terbuka)** — mode utama | Anda mengetuk kartu order sendiri. Begitu halaman detail terbuka, aplikasi menunggu *Jeda detail terbuka* lalu menggeser tombol **Ambil Order** dari kiri ke kanan. |
| **Klik Otomatis (Kartu Teratas)** | Selama AUTO: ON, aplikasi mengetuk kartu teratas (`tapX`, `tapY`) tiap *Interval klik*. Begitu detail terbuka, AUTO dimatikan agar Anda bisa memeriksa Tunai/Non-Tunai atau Prioritas/Pooling lalu menggeser sendiri. |
| **Klik + Geser Otomatis** | Mengetuk kartu teratas, menunggu *Jeda detail terbuka*, lalu langsung menggeser tombol Ambil Order (berantai). |

Cara aplikasi tahu "detail terbuka" tanpa membaca teks:
- Hanya **perpindahan halaman** Lalamove yang menjadi pemicu: `TYPE_WINDOW_STATE_CHANGED`, panel baru (`CONTENT_CHANGE_TYPE_PANE_APPEARED`), atau jendela Lalamove baru. Perubahan konten biasa di daftar order (timer, order baru) **tidak** memicu geser.
- Saat Lalamove baru dibuka dari aplikasi lain, pemicu diabaikan selama 1,2 detik agar daftar order tidak tergeser.
- Event saat Anda **kembali** ke daftar order diabaikan.
- `TYPE_VIEW_SCROLLED` dari Lalamove membatalkan geser yang sudah dijadwalkan dan menahan pemicu baru selama *Jeda setelah scroll*. Scroll karena tata letak (delta 0,0) tidak dihitung.
- Hanya ada **satu** geser terjadwal pada satu waktu, dan geser berikutnya baru boleh setelah *Jeda antar-geser*.
- Tidak ada gestur saat aplikasi lain, notification shade, atau keyboard sedang di depan, maupun saat overlay kalibrasi terbuka.

### Pengaman (disarankan tetap aktif)
**Matikan AUTO setelah geser otomatis berhasil** (bawaan: aktif). Setelah order diambil, Lalamove menampilkan slider lain (Tiba, Ambil Barang, Selesai) yang tidak boleh ikut tergeser otomatis. Nyalakan AUTO lagi lewat pill tepat sebelum mengetuk order berikutnya.

Mode Klik selalu berhenti begitu detail terbuka. Bila Lalamove sama sekali tidak mengirim event aksesibilitas (hasil klik tidak bisa dipastikan), mode Klik hanya mengetuk **sekali** lalu AUTO dimatikan demi keamanan. Mode Klik + Geser dalam kondisi itu tetap menggeser tanpa konfirmasi, sesuai pilihan mode.

## Pengaturan & nilai bawaan (layar 1080 × 2436)
| Pengaturan | Bawaan | Rentang |
| --- | --- | --- |
| Klik kartu teratas `tapX`, `tapY` | 540, 620 | dalam layar |
| Geser `swipeStartX` → `swipeEndX` pada `swipeY` | 140 → 950 pada 2230 | kiri → kanan, minimal 200 px |
| Jeda detail terbuka `detailOpenDelayMs` | 550 ms | 250–2000 |
| Durasi geser `swipeDurationMs` | 320 ms | 180–600 |
| Jeda setelah scroll `scrollGuardMs` | 900 ms | 300–2500 |
| Jeda antar-geser `swipeCooldownMs` | 3500 ms | 1500–10000 |
| Interval klik `tapIntervalMs` | 1800 ms | 800–5000 |

Semua nilai bisa diisi angka di layar utama, lalu tekan **SIMPAN SEMUA PENGATURAN**. Nilai di luar batas otomatis dikunci ke batas aman. **Reset Default** mengembalikan posisi & waktu ke bawaan tanpa mengubah mode, saklar AUTO, atau pengaman. Di layar selain 1080 × 2436, nilai bawaan disesuaikan otomatis, tetapi sebaiknya tetap lakukan kalibrasi.

## Kalibrasi di layar
Buka dari tombol **Kalibrasi di Layar** di aplikasi (Lalamove langsung dibuka di bawahnya) atau dari ikon bidik di pill.
- **Lingkaran oranye** (KLIK KARTU): seret ke kartu order teratas.
- **Garis cyan**: seret pegangan ↕ (atau garisnya) naik/turun sampai tepat di tombol **Ambil Order**. Titik **MULAI** dan **AKHIR** bisa digeser kiri/kanan.
- Panel menampilkan koordinat real-time dan tombol:
  - **Tes Geser**: overlay dilepas sebentar, lalu geser dijalankan pada garis tersebut.
  - **Simpan Posisi**: menyimpan posisi.
  - **Batal**: menutup tanpa menyimpan.

Selama kalibrasi terbuka, otomasi dijeda.

## Floating Widget (pill ringkas, dua baris)
- **Baris 1:** pegangan seret • titik status • **AUTO: ON/OFF** • label mode (ketuk untuk ganti **GESER → KLIK → KLIK+GESER**).
- **Baris 2:** **Geser** (swipe instan sekali tekan pada posisi tersimpan) • **Kalibrasi** • **Lalamove** • buka aplikasi • tutup widget.
- Titik status oranye berarti AUTO: ON tetapi Layanan Aksesibilitas belum aktif.
- Selama gestur berjalan, pill dibuat transparan & tembus sentuh agar tidak menghalangi tombol Lalamove.
- Aplikasi sengaja tidak menampilkan Toast saat AUTO dinyalakan, karena Toast di bagian bawah bisa menutupi tombol Ambil Order.

## Pemantau Lalamove (tanpa baca teks)
Kartu otomasi di layar utama menampilkan:
- **AKSI TERAKHIR**, misalnya `Geser otomatis • 14:05:31`.
- Status otomasi, pemicu halaman terakhir, dan event Lalamove terakhir (jenis, jam, id jendela, total event).

Bila "Event" tidak pernah bertambah saat Anda memakai Lalamove, berarti Lalamove tidak mengirim event aksesibilitas ke HP Anda. Mode Geser Otomatis tidak akan terpicu sendiri. Pakai tombol **Geser** di pill (satu ketukan) setelah membuka detail order.

## Shizuku (opsional)
Bila Shizuku terhubung (UserService IPC atau Direct Shell), ia hanya dipakai sebagai **cadangan** gestur (`input tap` / `input swipe`) ketika dispatchGesture aksesibilitas tidak tersedia. Shizuku juga dipakai sebagai cadangan untuk mendeteksi jendela yang sedang di depan (`dumpsys window`). Metode AIDL lama untuk membaca layar sudah dihapus. versionCode dinaikkan agar proses UserService lama diganti.

## Cara Build APK Otomatis di GitHub
1. Buat repositori baru yang kosong di GitHub, atau hapus dulu seluruh file lama agar tidak tercampur.
2. Ekstrak seluruh isi file ZIP ini.
3. Unggah seluruh isi folder hasil ekstrak ke root repositori. Pastikan `.github`, `app`, `gradle`, `build.gradle.kts`, dan `settings.gradle.kts` berada langsung di halaman utama repositori.
4. Buka tab **Actions** dan pilih workflow **Build Android APK** (Gradle 8.9, JDK 17 Temurin, `gradle assembleDebug --stacktrace`). Tunggu sampai centang hijau, lalu unduh artefak **`Asisten-Order-ID-Pembaca-2.3.7-debug`**.

## Urutan izin di HP (Android 13–15)
1. **Aksesibilitas** (wajib): ketuk *Buka Pengaturan Aksesibilitas*. Bila opsinya abu-abu, buka Info Aplikasi → menu ⋮ → *Izinkan setelan terbatas*.
2. **Floating Widget** (wajib untuk pill & kalibrasi): nyalakan saklar. Aplikasi meminta izin *Tampilkan di atas aplikasi lain* dan izin notifikasi (Android 13+).
3. **Kalibrasi**: tekan *Kalibrasi di Layar*, sesuaikan posisi di atas Lalamove, lalu *Tes Geser* dan *Simpan Posisi*.
4. Pilih mode, lalu nyalakan **AUTO: ON** di pill atau di aplikasi.
5. **Shizuku** (opsional): hanya bila ingin jalur cadangan gestur.
