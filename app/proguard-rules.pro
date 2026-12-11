# ProGuard/R8 rules KangFileX (release: minify + shrink resources).
# Prinsip: keep MINIMAL; tiap blok dijelaskan. Rules consumer bawaan (Room, Tink protobuf.pro,
# Compose, coroutines, AndroidX) sudah ikut otomatis lewat AAR/JAR masing-masing.
# Hasil ditegaskan lewat smoke test di emulator (lihat RELEASE.md), bukan hanya lolos build.

# --- Atribut yang dibaca runtime lewat refleksi/anotasi -------------------------------------
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault,SourceFile,LineNumberTable
# Nomor baris tetap ada untuk retrace; nama file asli disamarkan.
-renamesourcefileattribute SourceFile

# --- JSch (com.github.mwiede:jsch 2.28.9) ----------------------------------------------------
# Sumber: JSch memuat SELURUH algoritma (kex, cipher, mac, hostkey, signature, kompresi,
# random, userauth, KeyPairGen, ...) lewat Class.forName(<nama dari tabel config string>) lalu
# newInstance(). Tidak ada referensi statis ke kelas-kelas itu, jadi tanpa keep R8 menghapusnya dan
# negosiasi gagal (ClassNotFoundException -> "algorithm negotiation fail"). Dibatasi ke paket JSch
# saja; kelas aplikasi tetap diobfuscate.
-keep class com.jcraft.jsch.** { *; }
-keep interface com.jcraft.jsch.** { *; }

# --- smbj / mbassador (event bus) ------------------------------------------------------------
# Sumber: smbj mendaftarkan listener ke MBassador (SMBEventBus) yang menemukan method lewat anotasi
# @Handler secara refleksi; method itu tak dipanggil langsung sehingga akan dihapus/di-rename.
-keepclassmembers class * {
    @net.engio.mbassy.listener.Handler <methods>;
}
-keep @interface net.engio.mbassy.listener.** { *; }
-keepclassmembers class net.engio.mbassy.** { *; }

# --- BouncyCastle (dependensi transitif smbj, digunakan untuk kripto SMB3) ---------------------
# Sumber: BouncyCastleProvider.loadAlgorithms() memuat kelas "org.bouncycastle.jcajce.provider.*$Mappings"
# lewat Class.forName(string); JCE lalu membuat engine lewat refleksi dari nama kelas yang terdaftar
# di provider. Keep dibatasi ke paket provider JCA/JCE saja.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }

# --- Peringatan kelas hilang yang terbukti tak relevan (missing_rules.txt R8) -------------------
# javax.el: hanya dipakai filter EL opsional MBassador (ElFilter) yang tidak kita pakai di Android.
-dontwarn javax.el.**
# org.ietf.jgss: autentikasi Kerberos/SPNEGO smbj via GSS-API; tidak ada di Android dan app memakai NTLM saja.
-dontwarn org.ietf.jgss.**
# Dari -keep JSch di atas (R8 ikut menganalisis seluruh paket com.jcraft.jsch), referensi opsional JSch yang tak ada
# di Android: JNA/Pageant (Windows), JNDI (javax.naming, resolver SRV opsional), log4j (logger opsional),
# junixsocket (unix socket opsional), dan kelas ML-KEM di BouncyCastle 1.75 (kex post-quantum opsional; JSch
# melewati algoritma yang gagal dimuat). Daftar persis dari missing_rules.txt R8.
-dontwarn com.sun.jna.**
-dontwarn javax.naming.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.bouncycastle.crypto.DefaultBufferedBlockCipher
-dontwarn org.bouncycastle.crypto.modes.CTRModeCipher
-dontwarn org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
-dontwarn org.bouncycastle.crypto.kems.MLKEMExtractor
-dontwarn org.bouncycastle.crypto.params.MLKEM**
