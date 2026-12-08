package com.wantox86.kangfilex.presentation.ui.components

import android.view.WindowManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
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

/**
 * Mematikan pan DAN resize-oleh-sistem pada jendela dialog saat keyboard lunak (IME) muncul,
 * lalu membiarkan Compose menyusutkan konten lewat inset IME.
 *
 * Bukti (emulator API 34, Gboard, `dumpsys window` + `uiautomator dump`):
 * 1. Mode default dialog (`ADJUST_UNSPECIFIED`) membuat sistem menggeser (pan) seluruh jendela
 *    sehingga header dan tombol keluar dari layar (terutama landscape).
 * 2. `ADJUST_RESIZE` (percobaan sebelumnya) menghilangkan pan, tetapi untuk jendela dialog yang
 *    tidak ber-`FIT_INSETS_CONTROLLED` sistem lalu MENGECILKAN frame jendela di atas IME
 *    (`frame=[128,63][2400,502]`) dan inset IME yang diterima Compose menjadi 0
 *    (`WindowInsets.ime` = 0 walau `isVisible(ime)` = true). Pohon view tetap setinggi 953 px:
 *    viewport scroll `[200,1005]` jauh lebih tinggi dari ruang di atas IME (top 502), sehingga
 *    Port/Password/tombol tertutup keyboard dan `bringIntoView` menganggap field sudah terlihat.
 * 3. `ADJUST_NOTHING`: frame jendela tetap penuh (`frame=[128,63][2400,1016]`), tidak ada pan,
 *    dan inset IME dikirim ke Compose sehingga `windowInsetsPadding(WindowInsets.safeDrawing)`
 *    menyusutkan konten: viewport scroll menjadi `[200,491]` dengan IME top 502.
 *
 * Bit `SOFT_INPUT_STATE_*` dipertahankan.
 */
@Suppress("DEPRECATION")
@Composable
internal fun DisableDialogWindowPan() {
    val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
    SideEffect {
        val window = dialogWindow ?: return@SideEffect
        val currentMode = window.attributes?.softInputMode ?: 0
        val targetMode = dialogSoftInputModeFor(
            currentSoftInputMode = currentMode,
            adjustMask = WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
            adjustFlag = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        )
        if (targetMode != currentMode) {
            window.setSoftInputMode(targetMode)
        }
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
                ViewCompat.getWindowInsetsController(view)?.hide(WindowInsetsCompat.Type.ime())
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
internal fun rememberBringIntoViewOnFocusModifier(): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var isFocused by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val marginPx = with(density) { 8.dp.toPx() }
    val imeInsets = WindowInsets.ime
    val scrollViewport = LocalFormScrollViewport.current

    LaunchedEffect(isFocused) {
        if (!isFocused) return@LaunchedEffect
        suspend fun bringIn() {
            if (size.width > 0 && size.height > 0) {
                val margin = focusRevealMarginPx(scrollViewport.heightPx, size.height, marginPx)
                requester.bringIntoView(
                    Rect(
                        left = 0f,
                        top = -margin,
                        right = size.width.toFloat(),
                        bottom = size.height + margin
                    )
                )
            } else {
                requester.bringIntoView()
            }
        }
        bringIn()
        snapshotFlow { imeInsets.getBottom(density) to scrollViewport.heightPx }
            .distinctUntilChanged()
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
