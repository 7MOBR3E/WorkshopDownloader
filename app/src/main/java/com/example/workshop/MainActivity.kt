package com.example.workshop

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date

data class Mod(
    val id: String, val title: String, val image: String,
    val description: String, val info: List<Pair<String, String>>
)

fun extractId(input: String): String? {
    val text = input.trim()
    if (text.matches(Regex("\\d+"))) return text
    if (!text.contains("steamcommunity.com/")) return null
    return Regex("[?&]id=(\\d+)").find(text)?.groupValues?.get(1)
}

fun request(url: String, body: String? = null): String {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15000
    c.readTimeout = 15000
    try {
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        if (c.responseCode != 200) error("Steam returned HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

suspend fun loadMod(id: String): Mod = withContext(Dispatchers.IO) {
    val json = request(
        "https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/",
        "itemcount=1&publishedfileids%5B0%5D=$id"
    )
    val d = JSONObject(json).getJSONObject("response")
        .getJSONArray("publishedfiledetails").getJSONObject(0)
    if (d.optInt("result") != 1) error("Mod not found, private or removed")

    val appId = d.optString("consumer_app_id")
    val game = when (appId) {
        "1281930" -> "tModLoader (Terraria)"
        "105600" -> "Terraria"
        else -> "App $appId"
    }

    fun date(key: String) =
        DateFormat.getDateInstance().format(Date(d.optLong(key) * 1000))

    Mod(
        id, d.optString("title"), d.optString("preview_url"),
        d.optString("description").replace(Regex("\\[[^\\]]*]"), ""),
        listOf(
            "Mod ID" to id,
            "Game" to game,
            "Author (Steam ID)" to d.optString("creator"),
            "Size" to "%.2f MB".format(d.optLong("file_size") / 1048576.0),
            "Published" to date("time_created"),
            "Updated" to date("time_updated"),
            "Subscribers" to d.optString("subscriptions"),
            "Favorites" to d.optString("favorited"),
            "Views" to d.optString("views")
        )
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(primary = Color(0xFF64B5F6), onPrimary = Color(0xFF00274D))
            } else {
                lightColorScheme(primary = Color(0xFF1565C0), onPrimary = Color.White)
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }
}

@Composable
fun Screen() {
    var input by rememberSaveable { mutableStateOf("") }
    var mod by remember { mutableStateOf<Mod?>(null) }
    var message by remember { mutableStateOf("Paste a Workshop link to start") }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(
        Modifier.safeDrawingPadding().fillMaxSize()
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(
            12.dp, if (mod == null) Alignment.CenterVertically else Alignment.Top
        ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        OutlinedTextField(
            input, { input = it },
            label = { Text("Workshop URL or ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Button(enabled = !loading, onClick = {
            val id = extractId(input)
            mod = null
            if (id == null) {
                message = "That isn't a valid Workshop link"
            } else {
                message = ""
                loading = true
                scope.launch {
                    try {
                        mod = loadMod(id)
                    } catch (e: Exception) {
                        message = "Error: ${e.message}"
                    }
                    loading = false
                }
            }
        }) { Text("Show") }

        if (loading) CircularProgressIndicator()
        if (message.isNotEmpty()) Text(message)
        mod?.let { m ->
            SubcomposeAsyncImage(
                model = m.image,
                contentDescription = m.title,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f),
                loading = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                },
                error = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Image failed to load")
                    }
                }
            )
            Text(m.title, style = MaterialTheme.typography.headlineSmall)
            m.info.forEach { (label, value) -> Text("$label: $value") }
            DownloadSection(m)
            Text(m.description)
        }
    }
}
