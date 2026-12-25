package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.wantox86.kangfilex.data.thumbnail.Thumbnail
import com.wantox86.kangfilex.domain.thumbnail.MediaKind
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRepository
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRequest
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailResult

val THUMBNAIL_WIDTH = 56.dp
val THUMBNAIL_HEIGHT = 44.dp

/** `null` (preview/tes) = thumbnail nonaktif, semua berkas memakai ikon biasa. */
val LocalThumbnailRepository = staticCompositionLocalOf<ThumbnailRepository<Thumbnail>?> { null }

/** Thumbnail berkas jaringan beserta toggle-nya. */
class NetworkThumbnails(
    val enabled: Boolean,
    val onEnabledChange: (Boolean) -> Unit,
    val repository: ThumbnailRepository<Thumbnail>,
    val sourceIdFor: (providerId: String) -> String?
)

val LocalNetworkThumbnails = staticCompositionLocalOf<NetworkThumbnails?> { null }

/** Baris yang hanya lewat saat fling tidak sempat membuka berkas di server. */
private const val NETWORK_SETTLE_MS = 150L
private const val NETWORK_RETRY_MS = 15_000L
private const val NETWORK_RETRIES = 3

/** Lazy: coroutine hidup selama baris ada di komposisi, jadi otomatis batal saat baris tergulung. */
@Composable
fun rememberThumbnail(request: ThumbnailRequest?): Thumbnail? {
    val local = LocalThumbnailRepository.current
    val network = LocalNetworkThumbnails.current
    val repository = if (request?.remoteProviderId == null) local else network?.repository
    if (request == null || repository == null) return null
    var result by remember(request) { mutableStateOf(repository.peek(request.key)) }
    LaunchedEffect(request, repository) {
        if (result == null) {
            if (request.remoteProviderId != null) delay(NETWORK_SETTLE_MS)
            result = repository.load(request)
            // Gagal sementara (tidak masuk cache): baris yang masih terlihat mencoba lagi, terbatas.
            var retries = 0
            while (request.remoteProviderId != null && repository.peek(request.key) == null &&
                retries++ < NETWORK_RETRIES
            ) {
                delay(NETWORK_RETRY_MS)
                result = repository.load(request)
            }
        }
    }
    return (result as? ThumbnailResult.Ready)?.value
}

/** Kotak lebar tetap (tanpa lompatan layout); [fallback] tampil selama memuat atau bila gagal. */
@Composable
fun FileThumbnail(
    thumbnail: Thumbnail?,
    kind: MediaKind,
    modifier: Modifier = Modifier,
    fallback: @Composable () -> Unit
) {
    Box(
        modifier = modifier.size(THUMBNAIL_WIDTH, THUMBNAIL_HEIGHT),
        contentAlignment = Alignment.Center
    ) {
        val bitmap = thumbnail?.bitmap
        if (bitmap == null) {
            fallback()
        } else {
            Image(
                bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black)
            )
            if (kind == MediaKind.VIDEO) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = "Video",
                    tint = Color.White,
                    modifier = Modifier
                        .size(20.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                )
            }
        }
    }
}
