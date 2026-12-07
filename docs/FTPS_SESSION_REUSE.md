# Studi: dukungan `require_ssl_reuse` (vsftpd) untuk FTPES

Status: **studi selesai, tidak diimplementasikan** (KF-21 butir 3). Pesan "belum didukung" (BUG-5) tetap seperti apa adanya.
Tanggal studi: 2026-12-04. Batas waktu studi: ±60 menit.

## Masalah
vsftpd dengan `require_ssl_reuse=YES` (default vsftpd) menolak kanal data TLS yang tidak me-resume sesi TLS kanal kontrol:
`522 SSL connection failed: session reuse required` (setelah itu server bisa menutup sesi/crash). Server lain
(FileZilla Server, ProFTPD `TLSOptions`, Pure-FTPd) punya opsi serupa. Pada commons-net 3.11.1 (`FTPSClient`) kanal data
dibuat sebagai soket TLS baru yang tidak me-resume sesi kontrol (NET-408 / NET-621).

## Setup probe (sementara, tidak di-commit)
- Container `delfer/alpine-ftp-server` (vsftpd 3.0.5, `require_ssl_reuse` default YES), sertifikat self-signed uji
  (SAN `localhost`/`127.0.0.1`), port tinggi, data sintetis, password acak, dihapus setelah studi.
- Klien probe: JDK 21 (Azul 21.0.11) + commons-net 3.11.1, `FTPSClient` explicit (FTPES), PBSZ 0 / PROT P, passive.
- Baseline: login OK, `STOR` 200 KB -> `522 SSL connection failed: session reuse required` (terulang; TLS 1.3 dan TLS 1.2).

## Yang dicoba
1. **Soket data berlapis (layered) dengan host/port kontrol (API publik)**: `SSLSocketFactory.createSocket(plainDataSocket,
   controlHost, controlPort, true)` setelah `setSocketFactory(plain)` + override `_openDataConnection_`. Harapan: kunci cache
   sesi klien `host:port` = kontrol -> resume. **Hasil: gagal.** Penyebab (dibaca dari sumber JDK 21): `SSLSocketImpl` yang
   berlapis mengabaikan argumen `port`; `getPeerPort()` memakai `getPort()` soket dasar (port data PASV), sehingga pencarian
   `sessionHostPortCache` memakai `host:portData` dan tidak menemukan sesi kontrol ("No session to resume"). Tiket NewSessionTicket
   TLS 1.3 sudah dikonsumsi dan sesi ada di cache (`localhost:2121`), tapi kuncinya tidak cocok.
2. **Kesamaan parameter soket** (endpoint identification, client mode) untuk lolos pemeriksaan "endpoint id algorithm" JDK:
   tidak mengubah hasil.
3. **Injeksi sesi ke `sessionHostPortCache` via refleksi** (workaround umum NET-408): memerlukan
   `--add-opens java.base/sun.security.ssl` dan `java.base/sun.security.util`, yaitu API internal `sun.*`; di Android
   (Conscrypt) tidak berlaku sama sekali. Pada probe tetap tidak ter-resume (TLS 1.2 maupun 1.3; sebabnya tidak digali lebih jauh) dan, kalaupun berhasil,
   melanggar syarat "tidak bergantung API internal rapuh". **Tidak dipakai.**
4. Properti sistem (`jdk.tls.useExtendedMasterSecret=false`, dsb.) tidak relevan karena akar masalah adalah kunci cache, bukan
   algoritma resume.

## Mengapa tidak diterapkan
- Tidak ada jalur API publik di JSSE untuk menyuntikkan sesi atau menentukan kunci cache pada soket berlapis; jalur refleksi
  bergantung pada internal JDK yang rapuh dan tidak ada di Android (runtime sasaran aplikasi ini).
- Perilaku Conscrypt (Android) tidak bisa diverifikasi tanpa perangkat/emulator pada studi ini.
- Melemahkan TLS (mis. mematikan verifikasi, resume tanpa verifikasi) jelas tidak boleh; `HostBoundTrustManager` dan
  verifikasi hostname kanal data tetap dipertahankan.

## Opsi ke depan
1. **`SSLEngine` manual**: `SSLContext.createSSLEngine(controlHost, controlPort)` menerima peerHost/peerPort eksplisit sehingga
   kunci cache cocok dengan sesi kontrol; stream TLS kanal data dibangun sendiri (wrap/unwrap, task handshake, close_notify).
   Publik dan portabel, tetapi kompleks dan rawan (justru area bug upload terpotong Phase 3); perlu tes fake server dan QA
   Android (Conscrypt).
2. **Menunggu/menggantikan commons-net**: perbaikan upstream (NET-408/NET-621) atau pustaka FTP lain yang mendukung resume.
3. **Panduan pengguna**: server vsftpd dikonfigurasi `require_ssl_reuse=NO` (dengan `ssl_ciphers`/TLS modern tetap aktif) atau
   memakai server FTPS lain; aplikasi tetap menampilkan pesan jelas bahwa server mensyaratkan session reuse (BUG-5).
4. Bila diimplementasikan kelak: uji end-to-end terhadap vsftpd `require_ssl_reuse=YES` pada emulator/perangkat (upload dan
   download 200 KB/5 MB/300 MB dengan md5), dan jaga bahwa resume hanya terjadi untuk server yang sama dengan kanal kontrol.
