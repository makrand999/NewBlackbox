package top.niunaijun.blackboxa.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
internal object AppUpdates {
    private const val TAG = "AppUpdates"
    private const val UPDATE_DIRECTORY = "blackbox-updates"
    private const val LAST_OFFERED = "last_offered"
    private const val CHECK_INTERVAL_MS = 60 * 60 * 1000L
    private const val MAX_LISTING_BYTES = 512 * 1024L
    private val apkBase = "https://mitasia.in/apks/".toHttpUrl()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(3, TimeUnit.MINUTES)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val result = MutableLiveData<Result?>()
    private var checking = false
    private var manualRequested = false
    private var lastCheck: Long? = null

    sealed interface Result {
        data class Ready(val apk: File) : Result
        object Current : Result
        object Failed : Result
    }

    @MainThread
    fun check(context: Context, manual: Boolean = false) {
        if (result.value != null) return
        if (checking) {
            manualRequested = manualRequested || manual
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!manual && lastCheck?.let { now - it < CHECK_INTERVAL_MS } == true) return
        lastCheck = now
        checking = true
        manualRequested = manual
        val app = context.applicationContext
        scope.launch {
            val outcome = try {
                val release = withContext(Dispatchers.IO) { findRelease(app) }
                when {
                    release == null -> Result.Current
                    !manualRequested && preferences(app).getString(LAST_OFFERED, null) == release.fileName -> null
                    else -> withContext(Dispatchers.IO) {
                        val apk = cachedApk(app, release.fileName)
                        download(app, release, apk)
                        Result.Ready(apk)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed", e)
                Result.Failed
            }
            checking = false
            if (outcome is Result.Ready || manualRequested) result.value = outcome
        }
    }

    fun rememberOffer(context: Context, apk: File) {
        preferences(context).edit().putString(LAST_OFFERED, apk.name).apply()
    }

    fun cachedApk(context: Context, name: String): File = File(downloadDirectory(context), name)

    private fun preferences(context: Context) =
        context.getSharedPreferences(UPDATE_DIRECTORY, Context.MODE_PRIVATE)

    private fun downloadDirectory(context: Context) = File(context.cacheDir, UPDATE_DIRECTORY)

    private fun findRelease(context: Context): UpdateRelease? {
        val url = apkBase.newBuilder().addPathSegment("list").addPathSegment("").build()
        val entries = client.newCall(request(url)).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) throw IOException("Release list: HTTP ${response.code}")
            val source = body.source()
            if (source.request(MAX_LISTING_BYTES + 1)) throw IOException("Release list exceeds size limit")
            JSONArray(source.readUtf8())
        }
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        val debuggable = context.applicationInfo.isDebuggable()
        val files = (0 until entries.length()).asSequence().mapNotNull { index ->
            val entry = entries.optJSONObject(index) ?: return@mapNotNull null
            if (entry.optString("type") == "file") {
                entry.optString("name") to entry.optLong("size", -1)
            } else null
        }
        return UpdateRelease.latest(files, installed.versionName.orEmpty(), debuggable)
    }

    private fun download(context: Context, release: UpdateRelease, apk: File) {
        val directory = apk.parentFile!!
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create update cache")
        directory.listFiles()?.filter { it != apk }?.forEach { it.delete() }
        if (apk.isFile && apk.length() == release.size && isValidUpdate(context, release, apk)) return
        apk.delete()
        val partial = File(directory, "partial.apk")
        try {
            val url = apkBase.newBuilder().addPathSegment(release.fileName).build()
            client.newCall(request(url)).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) throw IOException("APK: HTTP ${response.code}")
                val length = body.contentLength()
                if (length != -1L && length != release.size) throw IOException("Unexpected APK length")
                val source = body.source()
                partial.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var remaining = release.size
                    while (remaining > 0) {
                        val read = source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (read == -1) throw IOException("Incomplete APK")
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                    if (!source.exhausted()) throw IOException("Unexpected data after APK")
                }
            }
            if (!isValidUpdate(context, release, partial)) throw IOException("APK does not match the installed app")
            if (!partial.renameTo(apk)) throw IOException("Cannot stage update APK")
        } finally {
            partial.delete()
        }
    }

    private fun request(url: HttpUrl) = Request.Builder()
        .url(url)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .build()

    private fun isValidUpdate(context: Context, release: UpdateRelease, apk: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
        val installedSigners = installed.signers()
        val candidateApp = candidate.applicationInfo ?: return false
        return candidate.packageName == installed.packageName &&
            candidate.versionName == release.versionName &&
            candidate.versionCodeLong() > installed.versionCodeLong() &&
            candidateApp.isDebuggable() == context.applicationInfo.isDebuggable() &&
            installedSigners.isNotEmpty() &&
            candidate.signers() == installedSigners
    }

    private fun ApplicationInfo.isDebuggable() = (flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun PackageInfo.signers(): Set<Signature> =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) signingInfo?.apkContentsSigners else signatures)
            ?.toSet().orEmpty()

    private fun PackageInfo.versionCodeLong() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()
}
