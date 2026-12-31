# RELEASE.md — KangFileX

Panduan rilis KangFileX (Android). Semua keystore, password, dan token **tidak pernah** masuk repo. Dokumen ini
hanya menyebut NAMA properti, bukan nilainya.

Status verifikasi release minified (R8) ada di bagian [Yang sudah / belum diverifikasi](#yang-sudah--belum-diverifikasi).

## 1. Bump versi

Satu-satunya tempat: `gradle.properties` di root repo.

```properties
KANGFILEX_VERSION_CODE=1          # integer, WAJIB naik tiap upload ke Play Console
KANGFILEX_VERSION_NAME=0.1.0-phase1   # SemVer, tampil ke pengguna
```

`applicationId` = `com.wantox86.kangfilex` (di `app/build.gradle.kts`, jangan diubah setelah rilis pertama di Play).
Pola: `versionCode` +1 setiap build yang diunggah; `versionName` ikut SemVer (`1.0.0`, `1.0.1`, ...).
Commit bump versi lewat branch + PR (jangan push langsung ke `main`), lalu beri tag `vX.Y.Z` setelah merge.

## 2. Keystore & signing (di LUAR repo)

`app/build.gradle.kts` membaca empat nilai ini dari properti Gradle (`~/.gradle/gradle.properties`, atau `-P...`) atau
dari environment variable dengan nama yang sama:

| Nama | Isi |
|---|---|
| `KANGFILEX_KEYSTORE_PATH` | path absolut file keystore, di luar repo |
| `KANGFILEX_KEYSTORE_PASSWORD` | password keystore |
| `KANGFILEX_KEY_ALIAS` | alias key |
| `KANGFILEX_KEY_PASSWORD` | password key |

Bila keempatnya lengkap, build `release` otomatis ditandatangani dengan key itu. Bila tidak ada, `assembleRelease`
tetap jalan tetapi menghasilkan APK **unsigned** (tidak bisa di-install). Untuk verifikasi LOKAL saja ada flag
`-PdebugSignRelease=true` (menandatangani release dengan debug keystore; JANGAN didistribusikan).

Membuat keystore (sekali saja, simpan cadangan terenkripsi di tempat aman; kehilangan key upload = repot di Play):

```bash
keytool -genkeypair -v -keystore ~/keys/kangfilex-upload.jks -alias kangfilex-upload \
  -keyalg RSA -keysize 4096 -validity 10000
# lalu isi ~/.gradle/gradle.properties (BUKAN file di repo), chmod 600:
# KANGFILEX_KEYSTORE_PATH=/Users/<you>/keys/kangfilex-upload.jks
# KANGFILEX_KEYSTORE_PASSWORD=...
# KANGFILEX_KEY_ALIAS=kangfilex-upload
# KANGFILEX_KEY_PASSWORD=...
```

Disarankan memakai Play App Signing (Google memegang app signing key; keystore di atas = upload key).
`.gitignore` sudah menolak `*.jks`, `*.keystore`, `*.apk`, `*.aab`.

## 3. Build

```bash
export JAVA_HOME=<JDK 17+>  ANDROID_HOME=<sdk>      # sdk.dir juga bisa di local.properties (jangan di-commit)

./gradlew testDebugUnitTest                          # regresi dulu (harapan: 0 gagal)
./gradlew assembleRelease                            # APK  -> app/build/outputs/apk/release/app-release.apk
./gradlew bundleRelease                              # AAB  -> app/build/outputs/bundle/release/app-release.aab (untuk Play)
# Verifikasi lokal tanpa keystore asli:
./gradlew assembleRelease bundleRelease -PdebugSignRelease=true
```

R8 aktif di `release` (`isMinifyEnabled = true`, `isShrinkResources = true`). Aturan keep ada di
`app/proguard-rules.pro` (tiap blok dijelaskan di komentar). Pesan "Missing classes detected" dari R8: lihat
`app/build/outputs/mapping/release/missing_rules.txt`, tambahkan `-dontwarn` HANYA setelah dipastikan kelas itu tidak dipakai di Android.

## 4. Verifikasi pasca-build

```bash
BT=$ANDROID_HOME/build-tools/35.0.0
APK=app/build/outputs/apk/release/app-release.apk
$BT/apksigner verify --print-certs $APK                     # signature valid, DN sesuai upload key
$BT/aapt dump badging $APK | grep -E "package|sdkVersion|uses-permission"   # versionCode/Name, targetSdk, izin
ls -la $APK app/build/outputs/bundle/release/app-release.aab                 # ukuran
ls -la app/build/outputs/mapping/release/mapping.txt                         # ada = R8 jalan
grep -c "com.jcraft.jsch.jce.AES128CTR ->" app/build/outputs/mapping/release/mapping.txt   # harus >= 1 (jsch tidak ikut terhapus)
```

Ukuran acuan build 2026-12-11 (debug-sign, R8 aktif): APK release ±6.5 MB, AAB ±6.7 MB, debug APK ±65 MB.

### Smoke test release di emulator/perangkat (WAJIB tiap rilis, pakai APK release minified)

Gunakan server uji SEMENTARA di jaringan lokal (container Docker `linuxserver/openssh-server`, `dperson/samba`,
`delfer/alpine-ftp-server`; password/key acak per sesi, dihapus setelah selesai). Dari emulator host = `10.0.2.2`.
Cek `adb logcat` bebas `FATAL EXCEPTION` kangfilex, `ClassNotFoundException`, `NoSuchMethodException`,
`NoSuchFieldException`, `MissingMethodException`.

- [ ] App start tanpa crash; dialog Compose terbuka; izin penyimpanan/notifikasi berfungsi.
- [ ] SFTP password: Test Connection memunculkan dialog TOFU (fingerprint SHA-256 cocok dengan server) → Trust & Connect → browse → upload kecil, md5 sama.
- [ ] SFTP private key (ed25519 + passphrase, via SAF): Test Connection berhasil; setelah restart app tetap bisa connect.
- [ ] SFTP key RSA (rsa-sha2) dan host key ecdsa/rsa; host key BERUBAH harus ditolak dengan peringatan MITM.
- [ ] SMB: negotiate SMB2/3, NTLM, copy kecil md5 sama; (bila server mewajibkan) signing/encryption.
- [ ] FTP plain, FTPES (explicit TLS), FTPS (implicit TLS); list + upload md5.
- [ ] Room: simpan server → force-stop → buka lagi → server masih ada; `known_hosts` (TOFU) tetap ada tanpa prompt ulang.
- [ ] Vault (Tink/Android Keystore): kredensial tersimpan terenkripsi; connect tanpa mengetik ulang setelah restart.
- [ ] Foreground service transfer + notifikasi progres/hasil tampil; notifikasi hasil memakai teks publik aman.
- [ ] Streaming video SMB (release): dialog "Putar langsung"/"Unduh dulu", seek, jeda lama, server di-`docker pause`,
      dua player sekaligus, tombol Stop di notifikasi, putus server. Ulangi "Putar langsung" setelah layar diputar
      (Activity dibuat ulang) dengan izin notifikasi belum diberikan.
- [ ] **Jalur kegagalan (bandingkan debug vs release, pesan harus SAMA dan spesifik)**. R8 me-rename kelas pustaka, jadi kode yang
      mengklasifikasi error lewat NAMA kelas hanya rusak di release. Wajib dicoba (Edit server -> Test Connection, dan salin berkas besar):
  - SMB: password salah (`Login gagal, cek username dan password`), port tertutup (`Server tidak terjangkau...`), server di-`docker pause`
    (`Koneksi timeout, server tidak merespons`), server dimatikan di tengah transfer (`Server terputus; transfer dibatalkan`).
  - FTP plain: password salah, port tertutup, batas koneksi per IP/421 (`Server menolak koneksi tambahan...`),
    server diputus di tengah transfer (matikan proses vsftpd sesi; `Server terputus; transfer dibatalkan`).
  - SFTP: password salah (`Autentikasi gagal, cek username dan password`), key asing (`Autentikasi gagal, key ditolak server atau username salah`), port tertutup.
  - Aturan kode: JANGAN membandingkan `javaClass.simpleName`/`name` kelas pustaka (smbj, commons-net, jsch); pakai `is` terhadap kelas terimpor.

## 5. Simpan mapping untuk de-obfuscate crash

Untuk SETIAP rilis yang dikirim, simpan `app/build/outputs/mapping/release/mapping.txt` (dan `configuration.txt`)
di tempat aman di luar repo, dinamai dengan versi + SHA commit (mis. `mapping-1.0.0-<sha7>.txt`). Jangan di-commit
(besar, ±40 MB). Upload juga ke Play Console (App bundle explorer → Downloads → Assets, atau otomatis
bila memakai AAB). Retrace lokal:

```bash
$ANDROID_HOME/cmdline-tools/latest/bin/retrace mapping-1.0.0-<sha7>.txt stacktrace.txt
```

## 6. Checklist Google Play Console

- **`MANAGE_EXTERNAL_STORAGE` (All files access)** — wajib deklarasi "Permissions declaration form".
  Alasan: *Core functionality* (kategori **File manager**): inti aplikasi adalah dual-pane file manager yang menjelajah,
  menyalin, memindah, mengganti nama dan menghapus berkas di seluruh penyimpanan internal/eksternal, lintas folder
  aplikasi lain, dan mentransfernya ke server SFTP/SMB/FTP. SAF per-folder tidak cukup karena pengguna perlu
  menjelajah seluruh pohon penyimpanan secara bebas dan melakukan operasi rekursif pada banyak folder sekaligus.
  Bahan justifikasi: video demo singkat (buka Pengaturan → "Allow access to manage all files" → tampilkan
  browsing penyimpanan + salin ke server), deskripsi alur, dan pernyataan bahwa data tidak dikirim ke pihak ketiga.
  Izin legacy (`READ_EXTERNAL_STORAGE` ≤ API 32, `WRITE_EXTERNAL_STORAGE` ≤ API 29) sudah dibatasi `maxSdkVersion`.
- **`FOREGROUND_SERVICE_DATA_SYNC`** — service `TransferForegroundService` bertipe `dataSync` (manifest
  `android:foregroundServiceType="dataSync"`). Alasan: transfer berkas (upload/download/salin) ke/dari server pengguna
  harus tetap berjalan ketika app di background dan menampilkan notifikasi progres; dimulai oleh aksi pengguna, berhenti
  saat transfer selesai/dibatalkan. Siapkan video yang menunjukkan transfer + notifikasi. Catatan Android 15: batas waktu
  `dataSync` (timeout FGS) belum diuji khusus; lihat bagian keterbatasan.
- **`FOREGROUND_SERVICE_MEDIA_PLAYBACK`** — service `StreamKeepAliveService` bertipe `mediaPlayback` menahan proses
  selama player eksternal memutar video langsung dari server SMB pengguna (notifikasi dengan tombol Stop). Pemutarnya
  aplikasi lain, bukan KangFileX, jadi Play bisa mempertanyakan tipe ini; siapkan penjelasan + video, atau ganti tipe
  bila ditolak.
- **`POST_NOTIFICATIONS`** — runtime permission (API 33+) untuk notifikasi progres/hasil transfer dan streaming; app tetap berfungsi bila ditolak.
- **Data safety (draf jawaban):** kredensial server (password, private key, passphrase) disimpan terenkripsi di perangkat
  (Tink AEAD dengan kunci di Android Keystore); tidak dikirim ke developer maupun pihak ketiga; tidak ada analytics/iklan/SDK pelacak;
  app hanya membuat koneksi langsung ke server yang dimasukkan pengguna (SFTP/SMB/FTP/FTPS). Data tidak dibagikan; enkripsi saat transit
  bergantung protokol yang dipilih pengguna (SFTP/SMB3/FTPES/FTPS terenkripsi; FTP plain TIDAK terenkripsi dan diperingatkan di UI);
  `allowBackup=false`. Pengguna dapat menghapus data dengan menghapus server/uninstall.
- **Kebijakan privasi:** wajib URL publik (belum ada di repo; buat dan cantumkan sebelum submit).
- **Target API:** `targetSdk`/`compileSdk` saat ini 35. Kebijakan Play mensyaratkan target API terbaru dalam batas waktu tahunan;
  cek persyaratan terkini (kemungkinan perlu 36) sebelum submit. Belum diuji di API 36.
- Konten rating, kategori (Tools/Productivity), screenshot, deskripsi, dan lain-lain: isi manual di Console.

## 7. Keterbatasan yang diketahui / belum diverifikasi

- Ed25519 (host key & user key) di Android < 13 (API < 33) belum teruji.
- Belum ada pengujian di perangkat fisik. Smoke release baru di emulator API 34 (rilis sebelumnya) dan API 35 (0.5.0);
  timeout `dataSync` FGS dan edge-to-edge Android 15/16 belum diuji khusus.
- Symlink: pada SFTP/lokal symlink tidak ditelusuri rekursif (aman dari loop); alias/symlink Samba sisi server tidak dideteksi klien SMB.
- Hardlink tidak dikenali (diperlakukan sebagai berkas biasa; salinan = duplikat).
- FTPES/FTPS hanya menerima sertifikat yang dipercaya trust store sistem (smoke 0.5.0 memakai CA uji yang dipasang di emulator).
  Server yang mewajibkan TLS session reuse (vsftpd `require_ssl_reuse=YES`) belum didukung, lihat `docs/FTPS_SESSION_REUSE.md`.
- Belum diuji pada smoke 0.5.0: SFTP key RSA dan host key RSA/ECDSA, SMB signing, SMB encrypt-required (AES-CCM/GCM via
  BouncyCastle belum terverifikasi di build minified), migrasi Room 1->2 dari data lama, skenario "chain terlalu banyak",
  scan jaringan SMB, buka berkas dengan aplikasi lain, dan pesan FTPS ditolak / mismatch tipe key SFTP (KF-35).
- Tes unit tidak menjalankan R8 (hanya `testDebugUnitTest`); regresi R8 hanya tertangkap lewat smoke manual di atas.

## 8. Rollback

- Play Console: halt rollout / rilis versi sebelumnya sebagai release baru dengan `versionCode` LEBIH BESAR (Play tidak mengizinkan menurunkan `versionCode`).
- Sideload: `adb install -r -d <apk lama>` hanya jika signature sama dan `versionCode` tidak lebih rendah (atau uninstall dulu: data lokal hilang).
- Kode: revert commit bump versi/perubahan di branch baru + PR; jangan force-push `main`.
- Kerusakan karena R8: sementara waktu hentikan rollout, perbaiki `proguard-rules.pro`, ulangi smoke test bagian 4.

## 9. Tabel QA release (isi per rilis)

Status: `OK` / `GAGAL` / `-` (belum diuji). Baris di bawah = verifikasi rilis 0.5.0 (versionCode 5), 2026-12-24,
emulator API 35, APK release minified bertanda tangan debug. Server uji: container sementara. Pesan jalur kegagalan
dicocokkan dengan teks yang diharapkan di bagian 4; build debug TIDAK dijalankan sebagai pembanding.

| Protokol / fitur | Emulator API 35 | Perangkat fisik | Catatan |
|---|---|---|---|
| App start + UI Compose, izin All Files + notifikasi | OK | - | |
| SFTP password + TOFU (ed25519) | OK | - | fingerprint cocok; md5 upload cocok |
| SFTP key ed25519 + passphrase (SAF) | OK | - | connect juga OK setelah restart app |
| SFTP host key berubah (ed25519) | OK | - | dialog peringatan; Tolak = pesan MITM |
| SFTP key RSA / host key ecdsa,rsa | - | - | belum diuji |
| SMB (Samba, NTLM) + daftar share | OK | - | md5 upload cocok |
| SMB scan jaringan | - | - | belum diuji |
| SMB signing/encryption wajib | - | - | belum diuji |
| FTP plain | OK | - | md5 upload cocok |
| FTPES (explicit) / FTPS (implicit) | OK | - | md5 upload cocok; CA uji di trust store sistem, `require_ssl_reuse=NO` |
| Room (server + known_hosts) setelah restart | OK | - | |
| Vault (kredensial + blob private key) setelah restart | OK | - | password/passphrase tidak ditemukan plaintext di data app |
| Foreground service transfer + notifikasi, Cancel | OK | - | tap notifikasi hasil membuka Detail |
| Jalur kegagalan SFTP (password, key ditolak, port tertutup) | OK | - | |
| Jalur kegagalan SMB (password, port tertutup, pause, mati di tengah transfer) | OK | - | |
| Jalur kegagalan FTP (password, port tertutup, 421, sesi diputus) | OK | - | |
| FTP transfer stall (server di-pause) | OK | - | Cancel berhenti; tanpa Cancel gagal dengan pesan timeout 45 detik |
| Buka berkas dengan aplikasi lain | - | - | belum diuji |
| Android < 13 (Ed25519 tanpa dukungan JCA) | - | - | belum diuji |
| Android 16 | - | - | belum diuji |
