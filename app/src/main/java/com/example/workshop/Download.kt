package com.example.workshop

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import `in`.dragonbra.javasteam.depotdownloader.DepotDownloader
import `in`.dragonbra.javasteam.depotdownloader.IDownloadListener
import `in`.dragonbra.javasteam.depotdownloader.data.DownloadItem
import `in`.dragonbra.javasteam.depotdownloader.data.PubFileItem
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.enums.EWorkshopFileType
import `in`.dragonbra.javasteam.steam.handlers.steamapps.License
import `in`.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import kotlinx.coroutines.*
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.lang.reflect.Modifier
import java.security.Security
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Library workaround: type 0 (normal mods) may be skipped otherwise
@Suppress("UNCHECKED_CAST")
private fun allowCommunityItems() {
    DepotDownloader::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && Set::class.java.isAssignableFrom(it.type) }
        .forEach { field ->
            field.isAccessible = true
            val set = field.get(null) as? MutableSet<Any>
            if (set != null && set.any { it is EWorkshopFileType }) {
                runCatching { set.add(EWorkshopFileType.from(0)) }
            }
        }
}

suspend fun downloadMod(
    context: Context, id: String, onStatus: (String) -> Unit, onProgress: (Float) -> Unit
): String = runInterruptible(Dispatchers.IO) {
    Security.removeProvider("BC")
    Security.addProvider(BouncyCastleProvider())
    allowCommunityItems()

    val dir = File(context.cacheDir, "mod_$id")
    dir.deleteRecursively()
    dir.mkdirs()

    val client = SteamClient()
    val manager = CallbackManager(client)
    val user = client.getHandler(SteamUser::class.java)!!
    val loggedOn = CountDownLatch(1)
    val gotLicenses = CountDownLatch(1)
    var licenses: List<License> = emptyList()
    var loginOk = false

    manager.subscribe(ConnectedCallback::class.java) { user.logOnAnonymous() }
    manager.subscribe(LoggedOnCallback::class.java) {
        loginOk = it.result == EResult.OK
        loggedOn.countDown()
    }
    manager.subscribe(LicenseListCallback::class.java) {
        licenses = it.licenseList
        gotLicenses.countDown()
    }

    var running = true
    var downloader: DepotDownloader? = null
    try {
        onStatus("Connecting to Steam...")
        client.connect()
        thread { while (running) manager.runWaitCallbacks(500L) }
        if (!loggedOn.await(30, TimeUnit.SECONDS) || !loginOk) error("Steam login failed")
        gotLicenses.await(10, TimeUnit.SECONDS)

        var failure: Throwable? = null
        val start = System.currentTimeMillis()
        val d = DepotDownloader(client, licenses)
        downloader = d
        d.addListener(object : IDownloadListener {
            override fun onStatusUpdate(message: String) = onStatus(message)
            override fun onDownloadFailed(item: DownloadItem, error: Throwable) {
                failure = error
            }
            override fun onChunkCompleted(
                depotId: Int, depotPercentComplete: Float,
                compressedBytes: Long, uncompressedBytes: Long
            ) {
                val p = if (depotPercentComplete > 1f) depotPercentComplete / 100f else depotPercentComplete
                onProgress(p)
                val seconds = (System.currentTimeMillis() - start) / 1000.0 + 0.1
                onStatus(
                    "%.2f MB, %.0f KB/s".format(
                        uncompressedBytes / 1048576.0, compressedBytes / 1024.0 / seconds
                    )
                )
            }
        })
        d.add(PubFileItem(1281930, id.toLong(), false, dir.absolutePath))
        d.finishAdding()

        val done = CountDownLatch(1)
        thread {
            try { d.awaitCompletion() } catch (e: Throwable) { failure = e }
            done.countDown()
        }
        if (!done.await(5, TimeUnit.MINUTES)) error("Download timed out")
        failure?.let { throw it }

        // tModLoader items hold one folder per version: take the newest
        val file = dir.walkTopDown()
            .filter { it.isFile && it.extension == "tmod" }
            .maxByOrNull {
                val v = it.parentFile!!.name.split('.').mapNotNull(String::toIntOrNull)
                v.getOrElse(0) { 0 } * 100 + v.getOrElse(1) { 0 }
            } ?: error("No .tmod file was downloaded")
        saveToDownloads(context, zipItem(dir, file))
    } finally {
        running = false
        runCatching { downloader?.close() }
        runCatching { client.disconnect() }
    }
}

private fun saveToDownloads(context: Context, file: File): String {
    if (Build.VERSION.SDK_INT < 29) {
        val target = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), file.name)
        file.copyTo(target, overwrite = true)
        return target.absolutePath
    }
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
        put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
        put(MediaStore.Downloads.RELATIVE_PATH, "Download/WorkshopMods")
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: error("Could not create the file")
    resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
    return "Download/WorkshopMods/${file.name}"
}

@Composable
fun DownloadSection(mod: Mod) {
    if (mod.info.none { it.second.startsWith("tModLoader") }) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(0f) }

    if (job == null) {
        Button(onClick = {
            progress = 0f
            job = scope.launch {
                try {
                    val path = downloadMod(context, mod.id, { status = it }, { progress = it })
                    progress = 1f
                    status = "Saved: $path"
                } catch (e: CancellationException) {
                    status = "Cancelled"
                    throw e
                } catch (e: Throwable) {
                    status = "Failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    job = null
                }
            }
        }) { Text("Download") }
    } else {
        LinearProgressIndicator(progress = { progress })
        OutlinedButton(onClick = { job?.cancel() }) { Text("Cancel") }
    }
    if (status.isNotEmpty()) Text(status)
}

private fun zipItem(dir: File, mod: File): File {
    val parent = mod.parentFile!!
    val root = if (parent.name.matches(Regex("\\d+\\.\\d+"))) parent.parentFile!! else parent
    val zip = File(dir.parentFile, mod.nameWithoutExtension + ".zip")
    java.util.zip.ZipOutputStream(zip.outputStream()).use { out ->
        root.walkTopDown()
            .onEnter { !it.name.startsWith(".") }
            .filter { it.isFile }
            .forEach { f ->
                out.putNextEntry(java.util.zip.ZipEntry(f.relativeTo(root).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
    }
    return zip
}
