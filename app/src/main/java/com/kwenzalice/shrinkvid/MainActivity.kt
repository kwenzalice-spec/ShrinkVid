package com.kwenzalice.shrinkvid

import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.*
import kotlinx.coroutines.*
import java.io.File

data class Vid(val uri: Uri, val name: String, val size: Long)

fun fmt(b: Long): String = when {
    b >= 1_000_000_000 -> "%.2f GB".format(b / 1e9)
    b >= 1_000_000 -> "%.1f MB".format(b / 1e6)
    else -> "%.0f KB".format(b / 1e3)
}

@UnstableApi
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App() }
    }
}

@UnstableApi
@Composable
fun App() {
    val ctx = LocalContext.current
    var videos by remember { mutableStateOf<List<Vid>>(emptyList()) }
    var quality by remember { mutableIntStateOf(1) }
    var progress by remember { mutableFloatStateOf(0f) }
    var status by remember { mutableStateOf("Select videos to start") }
    var busy by remember { mutableStateOf(false) }
    var savedTotal by remember { mutableLongStateOf(0L) }
    var transformer by remember { mutableStateOf<Transformer?>(null) }
    val scope = rememberCoroutineScope()

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        videos = uris.map { uri ->
            var name = "video.mp4"; var size = 0L
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni) ?: name
                    if (si >= 0) size = c.getLong(si)
                }
            }
            Vid(uri, name, size)
        }
        status = "${videos.size} videos selected"
    }

    val total = videos.sumOf { it.size }
    val factor = listOf(0.55, 0.35, 0.18)[quality]
    val est = (total * factor).toLong()
    val green = Color(0xFF25D366)

    MaterialTheme(colorScheme = darkColorScheme(primary = green)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("ShrinkVid", style = MaterialTheme.typography.headlineLarge, color = green)
                Text("Total saved: ${fmt(savedTotal)}")
                Text("Selected: ${videos.size}  •  ${fmt(total)}")
                Button(onClick = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                }, modifier = Modifier.fillMaxWidth()) { Text("Select Videos") }

                listOf("Same Quality 1080p", "Best Quality", "Smallest Size 720p").forEachIndexed { i, label ->
                    Row {
                        RadioButton(selected = quality == i, onClick = { quality = i })
                        Text(label, Modifier.padding(top = 12.dp))
                    }
                }
                if (total > 0) Text("Now ${fmt(total)}  ->  about ${fmt(est)}  (save ${fmt(total - est)})")

                LazyColumn(Modifier.weight(1f)) {
                    items(videos) { v ->
                        Text(v.name, maxLines = 1)
                        Text(fmt(v.size), color = Color.Gray)
                        Spacer(Modifier.height(8.dp))
                    }
                }

                if (busy) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Box(Modifier.fillMaxWidth().height(60.dp).background(Color.DarkGray)) {
                        Text("Ad placeholder", Modifier.padding(16.dp))
                    }
                    OutlinedButton(onClick = { transformer?.cancel(); busy = false; status = "Cancelled" },
                        modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
                }
                Text(status)

                Button(enabled = videos.isNotEmpty() && !busy, onClick = {
                    busy = true; progress = 0f
                    scope.launch {
                        var doneSaved = 0L
                        for ((index, v) in videos.withIndex()) {
                            status = "Compressing ${index + 1}/${videos.size}: ${v.name}"
                            val out = File(ctx.cacheDir, "out_${System.currentTimeMillis()}.mp4")
                            val height = listOf(1080, 1080, 720)[quality]
                            val bitrate = listOf(4_000_000, 2_500_000, 1_200_000)[quality]
                            val deferred = CompletableDeferred<Boolean>()
                            val settings = VideoEncoderSettings.Builder().setBitrate(bitrate).build()
                            val factory = DefaultEncoderFactory.Builder(ctx)
                                .setRequestedVideoEncoderSettings(settings).build()
                            val t = Transformer.Builder(ctx)
                                .setVideoMimeType(MimeTypes.VIDEO_H264)
                                .setEncoderFactory(factory)
                                .addListener(object : Transformer.Listener {
                                    override fun onCompleted(composition: Composition, result: ExportResult) {
                                        deferred.complete(true)
                                    }
                                    override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                                        status = "Error: ${e.message}"; deferred.complete(false)
                                    }
                                }).build()
                            transformer = t
                            val item = EditedMediaItem.Builder(MediaItem.fromUri(v.uri))
                                .setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(height))))
                                .build()
                            t.start(item, out.absolutePath)
                            val holder = ProgressHolder()
                            while (!deferred.isCompleted) {
                                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                                    progress = (index + holder.progress / 100f) / videos.size
                                }
                                delay(300)
                            }
                            if (deferred.await() && out.exists()) {
                                val values = ContentValues().apply {
                                    put(MediaStore.Video.Media.DISPLAY_NAME, "ShrinkVid_${v.name}")
                                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ShrinkVid")
                                }
                                val dest = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                                if (dest != null) {
                                    ctx.contentResolver.openOutputStream(dest)?.use { os ->
                                        out.inputStream().use { it.copyTo(os) }
                                    }
                                    doneSaved += (v.size - out.length()).coerceAtLeast(0)
                                }
                            }
                            out.delete()
                        }
                        savedTotal += doneSaved
                        progress = 1f; busy = false
                        status = "Done! Saved ${fmt(doneSaved)}. Check Movies/ShrinkVid"
                    }
                }, modifier = Modifier.fillMaxWidth()) { Text("Compress") }
            }
        }
    }
}
