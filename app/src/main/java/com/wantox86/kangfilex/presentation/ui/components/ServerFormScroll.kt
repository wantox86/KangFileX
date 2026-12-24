package com.wantox86.kangfilex.presentation.ui.components

import android.os.Build
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Nilai mask bit adjust (`WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST`) dalam bentuk
 * konstanta murni agar [dialogSoftInputModeFor] dapat diuji di tes JVM tanpa dependensi Android.
 */
internal const val SOFT_INPUT_ADJUST_MASK = 0xf0

/**
 * Nilai flag `WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING` dalam bentuk konstanta murni.
 */
internal const val SOFT_INPUT_ADJUST_NOTHING_FLAG = 0x30

/**
 * Menghitung `softInputMode` jendela dialog dengan mengganti bit adjust menjadi
 * `SOFT_INPUT_ADJUST_NOTHING` sambil mempertahankan bit `SOFT_INPUT_STATE_*` dan bit bendera
 * lainnya (mis. `SOFT_INPUT_IS_FORWARD_NAVIGATION`).
 */
internal fun dialogSoftInputModeFor(
    currentSoftInputMode: Int,
    adjustMask: Int = SOFT_INPUT_ADJUST_MASK,
    adjustFlag: Int = SOFT_INPUT_ADJUST_NOTHING_FLAG
): Int = (currentSoftInputMode and adjustMask.inv()) or adjustFlag

/** Nilai `SOFT_INPUT_ADJUST_RESIZE` dalam bentuk konstanta murni. */
internal const val SOFT_INPUT_ADJUST_RESIZE_FLAG = 0x10

/** Frame jendela dihitung dari tepi layar, bukan dari bawah status bar. */
private const val EDGE_TO_EDGE_WINDOW_FLAGS =
    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR

/** Peredupan latar setara AlertDialog (tema dialog `decorFitsSystemWindows=false` tidak selalu meredupkan). */
private const val DIALOG_DIM_AMOUNT = 0.6f

/**
 * API pertama tempat `ADJUST_NOTHING` benar-benar berlaku pada dialog ini. Di bawah API 31,
 * `DialogWrapper` Compose menimpa adjust jendela menjadi RESIZE bila
 * `decorFitsSystemWindows = false` (terlihat di `dumpsys window` API 30), jadi kode tidak melawannya.
 */
internal const val DIALOG_ADJUST_NOTHING_MIN_SDK = 31

/**
 * Bit adjust jendela dialog berinput: `ADJUST_NOTHING` di API 31+ (inset IME dikirim langsung),
 * `ADJUST_RESIZE` di bawahnya (sistem yang mengecilkan jendela di atas IME).
 */
internal fun dialogAdjustFlagFor(sdkInt: Int): Int =
    if (sdkInt >= DIALOG_ADJUST_NOTHING_MIN_SDK) SOFT_INPUT_ADJUST_NOTHING_FLAG
    else SOFT_INPUT_ADJUST_RESIZE_FLAG

/**
 * Menyiapkan jendela dialog berinput agar Compose sendiri yang menyusutkan konten lewat
 * `WindowInsets.safeDrawing`. Wajib dipanggil di dalam `Dialog` dengan
 * `decorFitsSystemWindows = false`.
 *
 * Perilaku tepi-ke-tepi di bawah ini terbukti di API 35. Di API 29/30 jendela tetap diukur dan
 * diposisikan oleh sistem/Compose (tidak tepi ke tepi); tata letaknya tetap benar karena konten
 * mengikuti ukuran jendela.
 *
 * 1. Jendela dibuat membentang dari tepi ke tepi layar. Tanpa ini (terbukti di API 35, `dumpsys window`)
 *    jendela dialog tetap "fit" status+navigation bar (`frame=[0,128][1080,2337]`) sementara isinya
 *    diukur setinggi 2399 px, sehingga tombol bawah terpotong di bawah gesture navigation bar.
 * 2. Adjust mode: lihat [dialogAdjustFlagFor]. Mode default (`ADJUST_UNSPECIFIED`) menggeser (pan)
 *    seluruh jendela; di API 34 `ADJUST_RESIZE` mengecilkan frame dialog dan membuat
 *    `WindowInsets.ime` bernilai 0.
 *
 * Bit `SOFT_INPUT_STATE_*` dipertahankan.
 */
@Suppress("DEPRECATION")
@Composable
internal fun ConfigureDialogImeWindow() {
    val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
    SideEffect {
        val window = dialogWindow ?: return@SideEffect
        val attributes = window.attributes
        val targetMode = dialogSoftInputModeFor(
            currentSoftInputMode = attributes.softInputMode,
            adjustMask = WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
            adjustFlag = dialogAdjustFlagFor(Build.VERSION.SDK_INT)
        )
        var changed = targetMode != attributes.softInputMode
        attributes.softInputMode = targetMode
        if (attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND == 0 ||
            attributes.dimAmount != DIALOG_DIM_AMOUNT
        ) {
            attributes.flags = attributes.flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            attributes.dimAmount = DIALOG_DIM_AMOUNT
            changed = true
        }
        if (attributes.flags and EDGE_TO_EDGE_WINDOW_FLAGS != EDGE_TO_EDGE_WINDOW_FLAGS) {
            attributes.flags = attributes.flags or EDGE_TO_EDGE_WINDOW_FLAGS
            changed = true
        }
        // Tanpa ini frame bergeser sebesar cutout di landscape dan sisi kanan isi keluar layar.
        val cutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (attributes.layoutInDisplayCutoutMode != cutoutMode) {
            attributes.layoutInDisplayCutoutMode = cutoutMode
            changed = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && attributes.fitInsetsTypes != 0) {
            attributes.fitInsetsTypes = 0
            changed = true
        }
        if (changed) window.attributes = attributes
    }
}

/**
 * Menyimpan tinggi viewport area scroll form (px). Diisi oleh kolom scroll lewat `onSizeChanged`
 * dan dibaca [rememberBringIntoViewOnFocusModifier] untuk (1) memicu scroll ulang tiap viewport
 * menyusut/melebar karena IME dan (2) menyempitkan margin bila viewport nyaris sebesar field.
 */
internal class FormScrollViewport {
    var heightPx by mutableIntStateOf(0)
}

internal val LocalFormScrollViewport = compositionLocalOf { FormScrollViewport() }

/**
 * Margin vertikal (px) di atas dan di bawah field saat di-scroll ke area terlihat: sebesar
 * [preferredPx] bila viewport cukup lega, selain itu dibagi dua dari sisa ruang
 * (`(viewport - field) / 2`) agar field tetap muat utuh di viewport kecil (mis. landscape dengan
 * keyboard teks). Nilai tidak pernah negatif; viewport tak diketahui (<= 0) memakai [preferredPx].
 */
internal fun focusRevealMarginPx(viewportPx: Int, fieldPx: Int, preferredPx: Float): Float {
    if (viewportPx <= 0 || fieldPx <= 0) return preferredPx
    val spare = (viewportPx - fieldPx) / 2f
    return spare.coerceIn(0f, preferredPx)
}

/**
 * Hanya perubahan setelah [baseline]: emisi awal yang sama dengan keadaan saat scroll pertama
 * dibuang (tidak men-scroll dua kali), tetapi perubahan yang terjadi SELAMA scroll pertama tetap
 * diteruskan (berbeda dengan `drop(1)` yang akan menelannya).
 */
internal fun <T> Flow<T>.changesSince(baseline: T): Flow<T> =
    distinctUntilChanged().dropWhile { it == baseline }

/** Di bawah tinggi ini (dp, sesudah inset IME/bar) judul + tombol bawah tidak menyisakan ruang field. */
internal const val REGULAR_FORM_MIN_AVAILABLE_DP = 360

/** Ruang minimal (dp, pada skala font 1.0) agar satu field berlabel terlihat utuh. */
internal const val FORM_MIN_FIELD_DP = 72

/**
 * Tinggi layar tanpa system bar. Mulai API 35 (targetSdk 35) `screenHeightDp` sudah mencakup system
 * bar, sebelum itu tidak. Tidak bergantung pada IME sehingga tidak berubah saat keyboard muncul.
 */
internal fun usableScreenHeightDp(screenHeightDp: Int, systemBarsDp: Int, sdkInt: Int): Int =
    if (sdkInt >= 35) screenHeightDp - systemBarsDp else screenHeightDp

/**
 * Layout kompak (tombol di atas) bila layarnya pendek, atau bila ruang yang benar-benar tersisa
 * sesudah inset terlalu kecil untuk tombol bawah (mis. skala font besar dengan keyboard).
 */
internal fun useCompactForm(usableScreenHeightDp: Int, availableHeightDp: Float): Boolean =
    isCompactFormHeight(usableScreenHeightDp) || availableHeightDp < REGULAR_FORM_MIN_AVAILABLE_DP

/**
 * True bila sisa tinggi di bawah header (terukur, jadi berlaku juga untuk header bertumpuk) tidak
 * cukup untuk satu field utuh. Header lalu ikut area gulir sehingga field tidak terpotong dan
 * tombol tetap bisa dicapai dengan menggulir ke atas.
 */
internal fun compactHeaderScrolls(
    availableHeightDp: Float,
    headerHeightDp: Float,
    fontScale: Float
): Boolean =
    headerHeightDp > 0f && availableHeightDp - headerHeightDp < FORM_MIN_FIELD_DP * maxOf(fontScale, 1f)

/** [usableScreenHeightDp] untuk konfigurasi saat ini; panggil di luar `Dialog` (inset jendela Activity). */
@Composable
internal fun rememberUsableScreenHeightDp(): Int {
    val density = LocalDensity.current
    val bars = WindowInsets.systemBars
    val barsDp = with(density) { (bars.getTop(this) + bars.getBottom(this)).toDp().value.toInt() }
    return usableScreenHeightDp(LocalConfiguration.current.screenHeightDp, barsDp, Build.VERSION.SDK_INT)
}

/**
 * Bidang (koordinat lokal field) yang diminta terlihat. Bila field + pesan error lebih tinggi dari
 * viewport, bagian BAWAH (pesan error) yang diutamakan.
 */
internal fun focusRevealRange(
    viewportPx: Int,
    fieldPx: Int,
    preferredPx: Float,
    preferBottom: Boolean
): Pair<Float, Float> {
    if (preferBottom && viewportPx in 1 until fieldPx) {
        return (fieldPx - viewportPx).toFloat() to fieldPx.toFloat()
    }
    val margin = focusRevealMarginPx(viewportPx, fieldPx, preferredPx)
    return (0f - margin) to fieldPx + margin
}

/** Jeda stabil (ms) tinggi IME sebelum field fokus di-scroll ulang ke area terlihat. */
internal const val IME_SETTLE_DEBOUNCE_MS = 120L

/** Batas tunggu (ms) sampai inset IME menjadi 0 setelah perintah menutup keyboard. */
internal const val IME_HIDE_TIMEOUT_MS = 1000L

/**
 * Menunggu sampai tinggi inset IME (px) bernilai <= 0 atau [timeoutMs] habis.
 * Mengembalikan true bila IME benar-benar sudah tertutup, false bila timeout
 * (IME tetap terbuka; pemanggil tetap harus men-scroll target ke area di atas IME).
 */
internal suspend fun awaitImeClosed(
    imeBottomPx: Flow<Int>,
    timeoutMs: Long = IME_HIDE_TIMEOUT_MS
): Boolean = withTimeoutOrNull(timeoutMs) { imeBottomPx.first { it <= 0 } } != null

/**
 * Menutup IME milik jendela dialog ini. Penting: harus dipanggil dari komposisi di DALAM
 * `Dialog` karena `LocalView`/`LocalFocusManager`/`LocalSoftwareKeyboardController` di luar dialog
 * mengacu ke jendela Activity, bukan jendela dialog yang memegang IME.
 * Dilakukan berlapis (controller Compose, clearFocus paksa, insets controller, dan
 * InputMethodManager) lalu diulang pada frame berikutnya karena satu panggilan bisa diabaikan
 * saat sesi input masih berpindah.
 */
@Composable
internal fun rememberDialogImeHider(): () -> Unit {
    val view = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager: FocusManager = LocalFocusManager.current
    return remember(view, keyboardController, focusManager) {
        {
            fun hideOnce() {
                keyboardController?.hide()
                val window = (view.parent as? DialogWindowProvider)?.window
                if (window != null) {
                    WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.ime())
                }
                val imm = view.context.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(view.windowToken, 0)
            }
            hideOnce()
            focusManager.clearFocus(force = true)
            view.post { hideOnce() }
        }
    }
}

/**
 * Mengembalikan [Modifier] yang otomatis menggulir field input agar tetap terlihat saat field
 * memperoleh fokus (tap maupun Tab/keyboard hardware) dan lagi setelah tinggi keyboard (IME)
 * stabil. Pemanggilan awal terjadi saat animasi IME baru mulai (inset masih kecil), sehingga
 * dipicu ulang tiap tinggi IME berhenti berubah selama [IME_SETTLE_DEBOUNCE_MS].
 *
 * Area gulir ditambah margin vertikal 8dp di atas dan bawah bounds field agar label mengambang
 * (`OutlinedTextField`) maupun teks pendukung di bawahnya tidak terpotong di tepi viewport.
 *
 * Catatan urutan fokus: form tidak menambahkan `focusProperties` atau `focusable` kustom,
 * sehingga navigasi Tab / tombol Next pada keyboard hardware maupun lunak mengikuti urutan
 * komposisi visual (Label, Host, [chip protokol], Port, [Share, Domain], switch anonim,
 * Username, Password, [switch passive], Root Path).
 */
@OptIn(ExperimentalFoundationApi::class, FlowPreview::class)
@Composable
internal fun rememberBringIntoViewOnFocusModifier(hasError: Boolean = false): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var isFocused by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val marginPx = with(density) { 8.dp.toPx() }
    val imeInsets = WindowInsets.ime
    val scrollViewport = LocalFormScrollViewport.current

    val preferBottom by rememberUpdatedState(hasError)

    LaunchedEffect(isFocused) {
        if (!isFocused) return@LaunchedEffect
        suspend fun bringIn() {
            if (size.width > 0 && size.height > 0) {
                val (top, bottom) = focusRevealRange(
                    scrollViewport.heightPx, size.height, marginPx, preferBottom
                )
                requester.bringIntoView(
                    Rect(left = 0f, top = top, right = size.width.toFloat(), bottom = bottom)
                )
            } else {
                requester.bringIntoView()
            }
        }
        // Tinggi field ikut diamati: pesan error yang baru muncul harus ikut digulir ke terlihat.
        fun layoutNow() = Triple(imeInsets.getBottom(density), scrollViewport.heightPx, size.height)
        val baseline = layoutNow()
        bringIn()
        snapshotFlow { layoutNow() }
            .changesSince(baseline)
            .debounce(IME_SETTLE_DEBOUNCE_MS)
            .collect { bringIn() }
    }

    return Modifier
        .onSizeChanged { size = it }
        .bringIntoViewRequester(requester)
        .onFocusEvent { focusState ->
            isFocused = focusState.isFocused
        }
}
