package io.github.lansmurf.herdr

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

data class BuildInfo(val sha: String, val size: Long, val code: Long, val name: String, val url: String)

private fun InputStream.sourceHash(): String = use {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(65536)
    while (true) {
        val n = read(buf)
        if (n == -1) break
        digest.update(buf, 0, n)
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}

class Updater(app: Application) : AndroidViewModel(app) {
    private val installedCode = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    private var installedHash: String? = null
    private var announced: BuildInfo? = null
    var available by mutableStateOf<BuildInfo?>(null)
        private set
    var progress by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var installer by mutableStateOf<Intent?>(null)
    private var checking: Job? = null

    private fun consumeAnnouncement() {
        val next = announced ?: return
        announced = null
        checkBuild(next)
    }

    private var nextAutomaticCheck = 0L

    fun checkAutomatically() {
        if (android.os.SystemClock.elapsedRealtime() >= nextAutomaticCheck) checkBuild()
    }

    fun checkBuild(latest: BuildInfo? = null) {
        if (progress != null || checking?.isActive == true) {
            if (latest != null) announced = latest
            return
        }
        if (latest == null) nextAutomaticCheck = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
        val app = getApplication<Application>()
        checking = viewModelScope.launch {
            try {
                val build = latest ?: Bridge.apk()
                val hash = installedHash ?: withContext(Dispatchers.IO) {
                    File(app.applicationInfo.sourceDir).inputStream().sourceHash()
                }.also { installedHash = it }
                available = if (build.code > installedCode || (build.code == installedCode && !hash.startsWith(build.sha))) build else null
                error = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // Silent when offline or before the first GitHub release is published.
            } finally {
                checking = null
                consumeAnnouncement()
            }
        }
    }

    fun pull() {
        val build = available ?: return
        if (progress != null) return
        val app = getApplication<Application>()
        error = null
        progress = 0f
        viewModelScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val updates = File(app.cacheDir, "updates").apply { mkdirs() }
                    val tmp = File(updates, "herdr.part.apk")
                    val apk = File(updates, "herdr.apk")
                    try {
                        val request = Request.Builder().url(build.url).build()
                        Bridge.publicClient.newCall(request).execute().use { response ->
                            check(response.code == 200) { "Download returned HTTP ${response.code}" }
                            val body = requireNotNull(response.body)
                            check(body.contentLength() == build.size) { "Build size changed. Refresh before pulling." }
                            tmp.outputStream().use { out ->
                                val input = body.byteStream()
                                val buf = ByteArray(65536)
                                var received = 0L
                                while (true) {
                                    ensureActive()
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    out.write(buf, 0, n)
                                    received += n
                                    progress = received.toFloat() / build.size
                                }
                            }
                        }
                        check(tmp.length() == build.size && tmp.inputStream().sourceHash().startsWith(build.sha)) {
                            "Download checksum mismatch"
                        }
                        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                        val pm = app.packageManager
                        val current = pm.getPackageInfo(app.packageName, flags)
                        val downloaded = pm.getPackageArchiveInfo(tmp.path, flags)
                        check(downloaded != null && downloaded.packageName == app.packageName &&
                            downloaded.longVersionCode == build.code && downloaded.versionName == build.name &&
                            build.code >= current.longVersionCode &&
                            requireNotNull(downloaded.signingInfo).apkContentsSigners.toSet() ==
                                requireNotNull(current.signingInfo).apkContentsSigners.toSet()) {
                            "Package, version or signature mismatch"
                        }
                        check(tmp.renameTo(apk)) { "Cannot save update" }
                    } finally {
                        if (tmp.exists() && !tmp.delete()) error = "Couldn’t remove incomplete download"
                    }
                    FileProvider.getUriForFile(app, "${app.packageName}.updates", apk)
                }
                installer = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = listOfNotNull("Update failed · ${e.message}", error).joinToString(" · ") }
            finally {
                progress = null
                consumeAnnouncement()
            }
        }
    }
}

@Composable
fun UpdateStrip(updater: Updater) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) updater.pull()
        else updater.error = "Allow installs from Herdr to pull updates."
    }
    LaunchedEffect(updater.installer) {
        updater.installer?.let {
            try { context.startActivity(it) }
            catch (e: Exception) { updater.error = "Installer unavailable · ${e.message}" }
            finally { updater.installer = null }
        }
    }
    updater.available?.let { build ->
        Row(Modifier.fillMaxWidth().clickable(enabled = updater.progress == null) {
            if (context.packageManager.canRequestPackageInstalls()) updater.pull()
            else try {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
            } catch (e: Exception) { updater.error = "Install settings unavailable · ${e.message}" }
        }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Update ready · v${build.name}", Modifier.weight(1f))
            Text(updater.progress?.let { "${(it * 100).toInt()}%" } ?: "Pull", fontWeight = FontWeight.SemiBold)
        }
        updater.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().height(2.dp)) }
        Rule()
    }
    updater.error?.let { Problem(it) { updater.checkBuild() } }
}
