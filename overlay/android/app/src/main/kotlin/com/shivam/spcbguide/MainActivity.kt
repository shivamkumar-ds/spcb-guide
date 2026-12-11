package com.shivam.spcbguide

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// SPCB Guide: the whole app is one offline page (assets/index.html) shown in a WebView.
// New versions come from this repo's GitHub Releases and are downloaded and installed inside the app.
class MainActivity : Activity() {
    companion object {
        const val REPO = "shivamkumar-ds/spcb-guide"
    }

    private lateinit var web: WebView
    private var updateBusy = false
    private var lastUpdateCheck = 0L
    private var pendingApk: File? = null
    private var installerLaunched = false
    private var permDialog: AlertDialog? = null
    private var promptDialog: AlertDialog? = null

    /** Lets the page (Home → "Check for updates") talk to the app. */
    inner class Bridge {
        @JavascriptInterface
        fun checkUpdate() {
            runOnUiThread { checkUpdate(true) }
        }

        @JavascriptInterface
        fun version(): String = myVersion()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#1B2A6B"))

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#F4F6FB"))
        root.addView(web, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)

        // Android 15+ draws apps edge-to-edge: keep content clear of the status and navigation bars.
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true      // lets the app remember your edited rates
        s.textZoom = 100                // ignore the phone's font-size setting so the layout stays intact
        s.setSupportZoom(false)
        web.addJavascriptInterface(Bridge(), "Android")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "http" || u.scheme == "https") {
                    try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) {}
                    return true
                }
                return false
            }
        }

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else web.loadUrl("file:///android_asset/index.html")

        checkUpdate(false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        // Back from "Install unknown apps" settings / the installer → continue the update.
        val apk = pendingApk
        if (apk != null && apk.exists() && installerLaunched) {
            installerLaunched = false
            showInstallPrompt(apk)
        } else if (apk != null && apk.exists()) {
            installApk(apk)
        } else if (!updateBusy && System.currentTimeMillis() - lastUpdateCheck > 30 * 60 * 1000) {
            checkUpdate(false)
        }
    }

    override fun onDestroy() {
        permDialog?.dismiss()
        promptDialog?.dismiss()
        web.destroy()
        super.onDestroy()
    }

    // ---------- updates ----------

    private fun myVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    private fun buildOf(v: String): Int =
        Regex("(\\d+)\\s*$").find(v)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun checkUpdate(manual: Boolean) = thread {
        lastUpdateCheck = System.currentTimeMillis()
        try {
            val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "SPCBGuide")
            if (c.responseCode != 200) throw Exception("GitHub said ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            c.disconnect()
            val tag = j.optString("tag_name").removePrefix("v")
            var found = ""
            val list = j.optJSONArray("assets")
            if (list != null) {
                for (i in 0 until list.length()) {
                    val a = list.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) {
                        found = a.optString("browser_download_url")
                        break
                    }
                }
            }
            val apkUrl = found
            val newer = buildOf(tag) > buildOf(myVersion())
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (newer && apkUrl.isNotEmpty()) {
                    if (updateBusy) return@runOnUiThread
                    updateBusy = true
                    AlertDialog.Builder(this)
                        .setTitle("Update available")
                        .setMessage("A new version of SPCB Guide ($tag) is available.")
                        .setCancelable(false)
                        .setPositiveButton("Update now") { _, _ -> startUpdate(apkUrl, tag) }
                        .setNegativeButton("Later") { _, _ -> updateBusy = false }
                        .show()
                } else if (manual) {
                    toast("You have the latest version (${myVersion()})")
                }
            }
        } catch (e: Exception) {
            if (manual) runOnUiThread { toast("Couldn't check for updates: ${e.message}") }
        }
    }

    /** Downloads the new APK inside the app (with progress), then opens Android's installer. */
    private fun startUpdate(url: String, tag: String) {
        val msg = TextView(this).apply {
            text = "Downloading SPCB Guide $tag…"
            setPadding(0, 0, 0, dp(12))
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(8))
            addView(msg)
            addView(progress)
        }
        val dlg = AlertDialog.Builder(this).setTitle("Updating SPCB Guide").setView(box).setCancelable(false).show()

        thread {
            try {
                val dir = File(cacheDir, "updates").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val out = File(dir, "SPCB-Guide-update.apk")
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("Accept", "application/octet-stream")
                try {
                    if (conn.responseCode !in 200..299) throw Exception("Server said ${conn.responseCode}")
                    val total = conn.contentLengthLong
                    var done = 0L
                    var lastPct = -1
                    conn.inputStream.use { input ->
                        out.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                done += n
                                val pct = if (total > 0) (done * 100 / total).toInt() else -1
                                if (pct != lastPct && pct >= 0) {
                                    lastPct = pct
                                    runOnUiThread {
                                        progress.isIndeterminate = false
                                        progress.progress = pct
                                        msg.text = "Downloading SPCB Guide $tag… $pct%"
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                runOnUiThread {
                    dlg.dismiss()
                    pendingApk = out
                    installApk(out)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dlg.dismiss()
                    updateBusy = false
                    AlertDialog.Builder(this)
                        .setTitle("Update failed")
                        .setMessage("${e.message}\n\nCheck your internet and try again.")
                        .setPositiveButton("Retry") { _, _ -> updateBusy = true; startUpdate(url, tag) }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
        }
    }

    /** Opens Android's installer. The first time, Android asks to allow installs from SPCB Guide. */
    private fun installApk(f: File) {
        permDialog?.dismiss()
        promptDialog?.dismiss()
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            permDialog = AlertDialog.Builder(this)
                .setTitle("One-time permission")
                .setMessage("Turn on \"Allow from this source\" for SPCB Guide, then come back. The update will continue by itself.")
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } catch (e: Exception) {
                        toast("Open Settings → Apps → SPCB Guide → Install unknown apps")
                    }
                }
                .setCancelable(false)
                .setNegativeButton("Later") { _, _ -> pendingApk = null; updateBusy = false }
                .show()
            return
        }
        pendingApk = f   // if the person backs out of the installer, ask again on return
        installerLaunched = true
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", f)
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast("Couldn't open the installer: ${e.message}")
        }
    }

    /** Shown when the person comes back from the installer without installing. */
    private fun showInstallPrompt(f: File) {
        promptDialog?.dismiss()
        promptDialog = AlertDialog.Builder(this)
            .setTitle("Finish updating")
            .setMessage("The update is downloaded. Tap Install to finish updating SPCB Guide.")
            .setCancelable(false)
            .setPositiveButton("Install") { _, _ -> installApk(f) }
            .setNegativeButton("Later") { _, _ -> pendingApk = null; updateBusy = false }
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
