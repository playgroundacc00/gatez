# Perubahan fork ini

Fork dari Forwiroh 0.3.1 (lisensi MIT). Dokumen ini mencatat perubahan
keamanan dan perbaikan bug yang dibuat di fork, beserta alasannya.

> **Status pengujian:** perubahan di bawah **belum teruji di perangkat
> fisik** dan belum dibuild dengan toolchain lengkap (JDK/Rust/Android SDK).
> Verifikasi yang sudah dilakukan sebatas pemeriksaan statis: `git diff
> --check`, parse XML manifest, dan pencarian sisa referensi library lama.
> Build pertama lewat GitHub Actions dan uji di HP asli masih diperlukan
> sebelum APK hasil fork dipakai untuk akses FTP.

## 1. Policy default fail-closed

Sebelumnya policy yang field `restricted`-nya hilang (atau `Policy::default()`)
berarti `restricted: false`: peer yang sudah pairing boleh menyambung ke
tujuan TCP/SOCKS mana pun, termasuk jaringan lokal dan loopback perangkat,
serta reverse forward di port mana pun.

Sekarang default-nya `restricted: true`, baik untuk `Policy::default()`,
deserialisasi JSON tanpa field `restricted`, maupun model respons
`PeerPolicy`. Akses tak terbatas hanya berlaku bila policy tersimpan secara
eksplisit berisi `"restricted": false` — nilai eksplisit itu tetap dihormati,
jadi pairing yang sudah dikonfigurasi tidak berubah perilakunya.

Konsekuensi: policy lama yang tidak menyebut `restricted` sekarang
diperlakukan sebagai restricted (hanya grant eksplisit yang berlaku), bukan
lagi terbuka. Test yang mengkodekan default lama disesuaikan, dan test baru
memastikan default fail-closed sambil menjaga `restricted: false` eksplisit.

## 2. Forward listener hanya loopback

`Node::forward` sekarang menolak alamat listen non-loopback dengan error
`forward listen address must be loopback`. Listener forward tidak punya
autentikasi klien lokal, jadi membuka port ke LAN berarti siapa pun di
jaringan lokal bisa memakai tunnel itu.

Di aplikasi Android, checkbox "Listen on all interfaces" dihapus dan TCP
forward selalu bind `127.0.0.1`. CLI memang sudah selalu memakai loopback.
Catatan: toggle serupa di aplikasi iOS/macOS/GTK belum dihapus; bila
diaktifkan di sana, core sekarang akan menolaknya dengan error di atas.

## 3. Event akses tidak lagi ditulis ke logcat

`NetworkService` sebelumnya menulis event `access_request` utuh (termasuk ID
peer dan tujuan akses) ke logcat Android. Baris itu dihapus; isi event tidak
pernah di-log.

## 4. Perbaikan bug scan QR (aplikasi tertutup saat klik "Scan invitation QR")

Dugaan penyebab — **belum terbukti**, karena tidak ada logcat dari perangkat
yang mengalami bug: alur lama memakai library
`com.journeyapps:zxing-android-embedded:4.3.0` (rilis 2021, berbasis Camera1
lama) lewat `IntentIntegrator`/`CaptureActivity`, dan `MainActivity` tidak
pernah meminta izin CAMERA runtime sendiri sebelum membuka scanner. Pada
perangkat/Android modern kombinasi itu dapat membuat activity scanner
langsung tertutup atau aplikasi crash, terutama bila izin kamera belum
diberikan.

Perbaikannya mengganti alur scan sepenuhnya:

- `ScanActivity` baru memakai Camera2 API langsung dengan preview
  `TextureView` dan `ImageReader` YUV_420_888; decode QR memakai ZXing core
  saja (`PlanarYUVLuminanceSource` dengan penanganan `rowStride`/`pixelStride`,
  `HybridBinarizer`, `MultiFormatReader` khusus QR_CODE, dan percobaan
  orientasi terotasi bila decode pertama gagal).
- `MainActivity` mengecek izin CAMERA dan memintanya secara runtime sebelum
  membuka scanner, menangani hasil permintaan izin, dan membungkus
  peluncuran scanner dengan try/catch yang menampilkan error di UI.
- Kamera tidak tersedia, izin dicabut, atau error Camera2 menghasilkan
  result error yang ditampilkan `MainActivity` (dengan saran memakai
  "Paste invitation"), bukan crash. Scan yang dibatalkan juga menampilkan
  pesan yang sama.
- Kamera dan thread latar ditutup di `onPause`/`onDestroy`.
- Dependensi `com.journeyapps:zxing-android-embedded` diganti
  `com.google.zxing:core:3.5.4` (versi stabil terbaru di Maven Central saat
  perubahan ini dibuat). Menampilkan QR undangan sekarang memakai
  `QRCodeWriter` dari zxing core, bukan `BarcodeEncoder`.
- `ScanActivity` terdaftar di manifest dengan `exported=false`, dan
  `android:hardwareAccelerated="true"` diset pada application.

## 5. Action GitHub Actions dipin ke commit SHA

Semua `uses:` action eksternal di `.github/workflows/*.yml` dipin ke commit
SHA penuh (hasil dereference tag resminya) dengan komentar versi tag asal,
misalnya `actions/checkout@<sha> # v7`. Workflow lokal
(`./.github/workflows/*.yml`) tidak diubah.

## 6. Tampilan Android lebih modern

UI `MainActivity` dimodernisasi tanpa mengubah perilaku, label tombol, alur
dialog, atau logika apa pun, dan tanpa dependensi baru (tetap
`android.app.Activity` + view framework dengan styling programatik, tanpa
Material/AppCompat):

- Palet teal selaras ikon aplikasi (`#013C42`/`#15695E`): header teal tua
  membulat, latar lembut, dan kartu putih membulat untuk status networking,
  Pair devices, Peers, Active tunnels, dan About.
- Kartu status punya indikator titik berwarna (hijau saat networking aktif,
  kuning saat berhenti/menunggu) dan pesan error hanya tampil bila ada.
- Tombol membulat dengan hierarki jelas dan efek ripple: aksi utama
  (Start networking, Scan invitation QR, Review request) teal pekat,
  aksi sekunder teal muda, aksi destruktif (Stop all networking, Stop VPN,
  Stop tunnel) outline merah.
- Baris peer, tunnel, dan permintaan pairing tampil sebagai kartu kecil;
  status peer dibedakan warna dan simbol terhubung/terputus.
- Mode gelap mengikuti `uiMode` sistem: warna latar, kartu, teks, dan
  tombol menyesuaikan dengan kontras yang cukup, termasuk tema malam
  (`values-night`) untuk dialog dan status bar. Status bar memakai teal
  tua selaras header.
- Layar scan QR mendapat pill petunjuk teal dan tombol Cancel membulat
  yang selaras.

## Cara build

### GitHub Actions (disarankan)

Push fork ini ke GitHub, lalu jalankan workflow **Android debug APK**
(`.github/workflows/android-apk.yml`) secara manual dari tab Actions
(`workflow_dispatch`), atau push ke branch `main`/`feat/**` yang menyentuh
path Android/Rust. APK debug hasil build tersedia sebagai artefak workflow.
Perlu diingat APK debug dari CI yang berbeda dapat memakai kunci signing
debug yang berbeda sehingga mungkin perlu uninstall APK sebelumnya.

### Toolchain lokal

Butuh JDK 17, Rust stabil ≥ 1.95, dan Android SDK/NDK:

```sh
sdkmanager 'platforms;android-35' 'build-tools;36.0.0' 'ndk;28.0.13004108' 'cmake;3.22.1'
rustup target add aarch64-linux-android x86_64-linux-android
cd apps/android
./gradlew assembleDebug assembleDebugAndroidTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Detail lengkap ada di `docs/android.md`. Test Rust: `cargo test` di root
repo.

## Fitur terencana berikutnya (belum diimplementasikan)

Auto-upload screenshot dari HP ke galeri `homepage.xo.je`:

- Setiap screenshot **baru** di HP diunggah otomatis ke galeri lewat
  endpoint `upload.php`, dikompres ke WebP di dalam aplikasi sebelum
  dikirim. Hanya screenshot baru, bukan seluruh galeri lama, dan tidak
  memakai MacroDroid — fitur ini hidup di aplikasi fork ini.
- **Syarat sebelum fitur boleh aktif:** endpoint `upload.php` dan
  `delete.php` galeri saat ini **tanpa autentikasi sama sekali**, jadi
  siapa pun yang tahu URL-nya bisa mengunggah/menghapus. Endpoint harus
  diberi token rahasia terlebih dahulu, dan aplikasi hanya boleh mengunggah
  dengan token itu.
- **Peringatan privasi:** semua screenshot akan terkirim tanpa penyaringan
  isi, termasuk screenshot sensitif (chat pribadi, OTP, data keuangan,
  dan sebagainya). Karena itu fitur harus **opt-in** dengan saklar yang
  jelas di aplikasi, mati secara default, dan pengguna harus paham bahwa
  mengaktifkannya berarti setiap screenshot baru meninggalkan HP.


Pseudo-mesh lewat hub (ide zainal, 2026-12-17; **belum diputuskan**
untuk dikerjakan, belum diimplementasikan):

- Model saat ini berpasangan satu-satu, bukan mesh: HP terhubung ke
  peer `muse` dan (nanti) ke laptop kantor, tetapi `muse` dan laptop
  tidak saling terhubung lewat HP.
- Usulan realistis untuk fork ini adalah hub: satu perangkat yang
  selalu menyala (mis. VM Muse) menjadi pusat. Semua perangkat pairing
  ke hub, hub memegang daftar anggota, dan koneksi antaranggota
  diteruskan/diperkenalkan oleh hub sehingga terasa seperti satu
  jaringan tanpa membangun routing IP virtual ala Tailscale.
- Syarat keamanan sebelum dikerjakan: izin tetap per peer dan
  fail-closed (anggota baru tidak otomatis boleh mengakses semua
  anggota), hub tidak boleh bisa membaca isi koneksi antaranggota
  (tetap terenkripsi ujung-ke-ujung), dan pencabutan satu anggota harus
  langsung memutus aksesnya ke semua anggota lain.
- Mesh sejati (IP virtual per perangkat, routing, TUN di semua
  perangkat) dinilai di luar cakupan fork ini; untuk kebutuhan itu
  Tailscale/Headscale/ZeroTier lebih masuk akal.
- Pemicu mengerjakan: laptop kantor benar-benar ikut ter-pairing,
  sehingga pairing manual satu-satu mulai terasa repot.

## Rebrand: Gatez

Fork ini diganti namanya menjadi **Gatez** (dari *gate* = gerbang, HP sebagai gerbang
koneksi). Nama aplikasi Android, judul UI, notifikasi, dan sesi VPN memakai Gatez;
`applicationId` menjadi `org.gatez.app` sehingga dapat terpasang berdampingan dengan
Forwiroh asli (pairing perlu diulang karena identitas aplikasi baru). Namespace/package
Java, nama crate Rust, nama library JNI, dan skema URI pairing `forwiroh://` sengaja
dipertahankan agar kompatibel dengan CLI upstream di sisi lain.


## 7. Koneksi bertahan saat layar mati (auto-reconnect)

Gejala: setiap layar HP mati, peer terputus dan harus reconnect manual.
Penyebabnya: service lama tidak memegang WakeLock/WifiLock dan tidak punya
pengecualian baterai, jadi Doze/suspend membekukan proses melewati idle
timeout QUIC (keepalive 20 detik, `max_idle_timeout` 60 detik di
`crates/forwiroh/src/node.rs`) dan sesi peer mati; selain itu memang tidak
ada auto-reconnect sama sekali.

Perbaikannya berlapis, semuanya di sisi Android:

- **Cegah suspend:** selama networking aktif, `NetworkService` memegang
  `PARTIAL_WAKE_LOCK` dan `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` di
  API 29+, fallback `WIFI_MODE_FULL`), keduanya dilepas saat Stop
  networking/`onDestroy`. Kegagalan mengambil lock tidak membuat service
  crash. Permission baru: `WAKE_LOCK`, `ACCESS_WIFI_STATE`,
  `CHANGE_WIFI_STATE`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- **Pengecualian baterai:** `MainActivity` menampilkan section Battery
  dengan tombol "Allow unrestricted battery use" hanya bila aplikasi belum
  dikecualikan dari optimasi baterai; tombol membuka dialog sistem
  (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, fallback ke halaman
  pengaturan baterai) dan section hilang setelah diizinkan.
- **Auto-reconnect peer:** peer yang pernah terhubung dilacak dari event
  core `connected`/`disconnected`. Bila terputus bukan karena tindakan
  pengguna, service mencoba menyambung lagi lewat op `peer_services`
  (yang mendial peer) dengan backoff 5, 15, 30, lalu 60 detik berulang,
  satu percobaan per peer pada satu waktu. `peer_disconnect`/`peer_revoke`
  manual menandai peer sebagai sengaja diputus dan tidak akan
  di-reconnect; connect manual berikutnya menghapus tanda itu.
- **Bertahan dari process death:** daftar peer yang harus tetap terhubung
  disimpan di SharedPreferences dan service menjadi `START_STICKY`
  (kecuali intent Stop). Setelah core siap, peer tersimpan di-reconnect
  dengan backoff yang sama. Tunnel dan VPN **tidak** dibuat ulang
  diam-diam — hanya sesi peer.
- **Picu segera:** saat layar menyala (`ACTION_SCREEN_ON`) dan saat
  jaringan default tersedia lagi, backoff direset dan percobaan reconnect
  dilakukan segera, selain `network_change` yang sudah ada.

Biaya: menjaga CPU/Wi-Fi tetap bangun selama networking aktif memakai
baterai lebih banyak, terutama bila pengecualian baterai diberikan. Stop
all networking melepas semua lock dan membatalkan reconnect. Perbaikan ini
**belum teruji di perangkat fisik** — perilaku Doze dan OEM battery killer
berbeda-beda per merek HP, jadi uji layar mati lama di HP asli tetap
diperlukan.

Ikon aplikasi juga diganti: huruf G mint dengan panah ivory melewati gerbangnya di latar teal gelap (`gatez-logo.svg` + raster Android/iOS/README), menggantikan logo F/W upstream.

APK diterbitkan otomatis ke release publik `gatez-latest` oleh workflow Android, jadi bisa diunduh tanpa login GitHub.

Log aktivitas di aplikasi Android: bagian "Log aktivitas" menampilkan 30 baris terakhir (lihat lengkap, salin, bagikan, hapus), tersimpan di no-backup storage maksimal 500 baris. Yang dicatat: networking mulai/berhenti, core siap, event peer (connected/disconnected/connecting/paired/dll), jadwal+hasil auto-reconnect, jaringan tersedia/hilang, layar menyala, operasi manual berhasil/gagal, jenis akses masuk (socks/tcp/reverse) tanpa alamat tujuan, dan error. Undangan pairing, isi policy, alamat tujuan/host, dan identitas peer penuh tidak pernah masuk log (peer dipotong 8 karakter). Log tidak dikirim ke mana pun kecuali zainal menyalin/membagikannya sendiri.
