package com.arin.movie

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Everything made so far, shot by shot, while the film is still being made (owner's request, 2026-12-07): small
 * pictures decoded off the main thread and kept, and each clip played right here — one shot, or all finished ones
 * in order.
 */
@Composable
fun ShotsSoFar(shots: List<MovieMaker.ShotFiles>) {
    val made = shots.filter { it.still != null || it.raw != null || it.clip != null || it.preview != null }
    if (made.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    var playing by remember { mutableStateOf<List<File>?>(null) }
    var picture by remember { mutableStateOf<File?>(null) }
    val finished = shots.mapNotNull { it.clip }
    Surface(color = colors.surfaceVariant, contentColor = colors.onSurface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Made so far", style = MaterialTheme.typography.titleSmall)
            Text(
                "${made.size} of ${shots.size} shots have something · ${finished.size} finished. Tap a shot to see it. " +
                    "Stopping keeps all of this; Resume carries on from here.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(made, key = { it.i }) { s ->
                    val video = s.clip ?: s.raw ?: s.preview
                    Column(Modifier.clickable {
                        if (video != null) playing = listOf(video) else picture = s.still
                    }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(72.dp, 112.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                            s.still?.let { Thumb(it) }
                            if (video != null) Text("▶", color = Color.White, style = MaterialTheme.typography.titleLarge)
                        }
                        Text("Shot ${s.i + 1}", style = MaterialTheme.typography.labelSmall)
                        Text(
                            when {
                                s.clip != null -> when (s.status) { "talk" -> "speaking"; "motion" -> "moving"; else -> "finished" }
                                s.raw != null -> "moving, no lips yet"
                                s.preview != null -> "preview · full clip coming"
                                else -> "picture"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            if (finished.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { playing = finished }) { Text("Play all finished shots (${finished.size})") }
            }
        }
    }
    playing?.let { list -> Player(list) { playing = null } }
    picture?.let { f -> PictureView(f) { picture = null } }
}

/** Small pictures, decoded once at thumbnail size (no lag while scrolling or while the film is being made). */
private object Thumbs {
    private val cache = object : android.util.LruCache<String, Bitmap>(60) {}
    suspend fun load(f: File, maxPx: Int = 240): Bitmap? = withContext(Dispatchers.IO) {
        val key = f.path + ":" + f.lastModified() + ":" + maxPx
        cache.get(key) ?: runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()?.also { cache.put(key, it) }
    }
}

@Composable
private fun Thumb(f: File) {
    val bmp by produceState<Bitmap?>(null, f.path, f.lastModified()) { value = Thumbs.load(f) }
    bmp?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
}

/** Plays the clips one after another, full screen. */
@Composable
private fun Player(files: List<File>, onClose: () -> Unit) {
    var index by remember(files) { mutableStateOf(0) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (files.size > 1) "${files[index].name.substringBefore('.').drop(1).toIntOrNull()?.plus(1)?.let { "Shot $it" } ?: ""} · ${index + 1} of ${files.size}"
                    else files[0].name.substringBefore('.').drop(1).toIntOrNull()?.plus(1)?.let { "Shot $it" } ?: "",
                    color = Color.White, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClose) { Text("Close") }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setMediaController(android.widget.MediaController(ctx).also { it.setAnchorView(this) })
                            setOnErrorListener { _, _, _ -> true }   // a clip that can't play is skipped, not a crash
                        }
                    },
                    update = { v ->
                        v.setOnCompletionListener { if (index + 1 < files.size) index++ }
                        v.setOnErrorListener { _, _, _ -> if (index + 1 < files.size) index++; true }
                        if (v.tag != files[index].path) {
                            v.tag = files[index].path
                            v.setVideoPath(files[index].path)
                            v.start()
                        }
                    },
                    onRelease = { it.stopPlayback() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun PictureView(f: File, onClose: () -> Unit) {
    val bmp by produceState<Bitmap?>(null, f.path) { value = Thumbs.load(f, 1600) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Picture only — not filmed yet", color = Color.White, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Close") }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                bmp?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
            }
        }
    }
}
