package com.aardapeker.forklog

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var statusNote: TextView
    private lateinit var mainButton: TextView
    private lateinit var filesCard: View
    private lateinit var notifyCard: View
    private lateinit var updatesCard: View
    private lateinit var controlCard: View
    private var unobserve: (() -> Unit)? = null

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        if (Pairing.parse(text) == null) toast("That isn't a Forklog code. Open Forklog on your PC and scan its code.")
        else ForklogService.start(this, text)
    }

    private val notifyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshCards() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(build())
    }

    override fun onStart() {
        super.onStart()
        unobserve = ForklogState.observe(::render)
    }

    override fun onStop() {
        unobserve?.invoke()
        unobserve = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshCards()
    }

    // ---- actions

    private fun onMainButton() {
        if (ForklogState.current.status != ForklogState.Status.OFF) {
            ForklogService.stop(this)
            return
        }
        if (!Environment.isExternalStorageManager()) {
            toast("Allow All files access first, so your PC can see your files.")
            return openFilesAccess()
        }
        if (needsNotifyPermission()) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        scanner.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the code in Forklog on your PC")
                .setBeepEnabled(false)
                .setOrientationLocked(false),
        )
    }

    private fun openFilesAccess() = tryStart(
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
    )

    private fun appDetails() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

    /** HyperOS/MIUI's Autostart list; falls back to the app's info page on other builds. */
    private fun openAutostart() = tryStart(
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        appDetails(),
    )

    private fun tryStart(vararg intents: Intent) {
        for (i in intents) try { startActivity(i); return } catch (_: Exception) {}
        toast("Couldn't open that setting")
    }

    private fun needsNotifyPermission() = Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // ---- state

    private fun render(s: ForklogState.Snapshot) {
        val (color, title) = when (s.status) {
            ForklogState.Status.OFF -> MUTED to "Off"
            ForklogState.Status.CONNECTING -> AMBER to "Connecting to ${s.pc}…"
            ForklogState.Status.CONNECTED -> ACCENT to "Connected to ${s.pc}"
        }
        (statusDot.background as GradientDrawable).setColor(color)
        statusText.text = title
        statusNote.text = when (s.status) {
            ForklogState.Status.OFF -> s.message ?: "Open Forklog on your PC, then scan the code it shows."
            ForklogState.Status.CONNECTING -> "Over your Wi-Fi, encrypted with the key in the code."
            ForklogState.Status.CONNECTED -> "Your PC can see your recent files and send you new ones. Stops by itself after 15 idle minutes or if Wi-Fi changes."
        }
        mainButton.text = if (s.status == ForklogState.Status.OFF) "Scan the PC code" else "Stop"
        styleButton(mainButton, primary = s.status == ForklogState.Status.OFF)
    }

    private fun refreshCards() {
        if (!::filesCard.isInitialized) return
        filesCard.visibility = if (Environment.isExternalStorageManager()) View.GONE else View.VISIBLE
        notifyCard.visibility = if (needsNotifyPermission()) View.VISIBLE else View.GONE
        updatesCard.visibility = if (packageManager.canRequestPackageInstalls()) View.GONE else View.VISIBLE
        controlCard.visibility = if (ForklogControl.enabled) View.GONE else View.VISIBLE
    }

    // ---- views

    private fun build(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(56), dp(20), dp(32))
        }
        column += text("Forklog", 34f, Color.WHITE, bold = true)
        column += text("Use your phone from your PC, over your own Wi-Fi.", 15f, MUTED).spaced(top = 4, bottom = 24)

        column += card {
            val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            statusDot = View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(MUTED) } }
            row.addView(statusDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) })
            statusText = text("Off", 18f, Color.WHITE, bold = true)
            row.addView(statusText)
            it += row
            statusNote = text("", 14f, MUTED).spaced(top = 8)
            it += statusNote
        }

        mainButton = text("Scan the PC code", 17f, BG, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { onMainButton() }
        }
        column.addView(mainButton, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(16), 0, dp(8)) })

        filesCard = card {
            it += text("Allow All files access", 16f, Color.WHITE, bold = true)
            it += text(
                "Forklog shows your PC the recent photos, videos, audio and documents that your apps save (WhatsApp, Downloads, Camera, Screenshots…). " +
                    "Android only lets apps read other apps' documents with this permission. Files are read only while your PC is connected, " +
                    "travel encrypted over your Wi-Fi, and nothing goes to the internet. Apps' private storage stays off-limits.",
                14f, MUTED,
            ).spaced(top = 6, bottom = 12)
            it += pill("Open setting") { openFilesAccess() }
        }
        column += filesCard

        notifyCard = card {
            it += text("Allow notifications", 16f, Color.WHITE, bold = true)
            it += text("So you always see when Forklog is on, with a Stop button.", 14f, MUTED).spaced(top = 6, bottom = 12)
            it += pill("Allow") { notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        column += notifyCard

        updatesCard = card {
            it += text("Allow updates from the PC", 16f, Color.WHITE, bold = true)
            it += text(
                "Then the PC app can send a new version of Forklog, and Android asks you before installing it. " +
                    "It only works for Forklog itself, signed with the same key.",
                14f, MUTED,
            ).spaced(top = 6, bottom = 12)
            it += pill("Allow") {
                tryStart(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }
        column += updatesCard

        controlCard = card {
            it += text("Allow control from the PC", 16f, Color.WHITE, bold = true)
            it += text(
                "Lets your PC tap, scroll, press Back and Home, and type on this phone, but only while you share your screen with it. " +
                    "Turn on \"Forklog control\" in Accessibility. If Android says it's a restricted setting, open App info, " +
                    "tap ⋮ at the top and choose \"Allow restricted settings\" first.",
                14f, MUTED,
            ).spaced(top = 6, bottom = 12)
            val row = LinearLayout(context)
            row.addView(pill("Accessibility") { tryStart(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            row.addView(pill("App info") { tryStart(appDetails()) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            it += row
        }
        column += controlCard

        if (Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco")) {
            column += card {
                it += text("On Xiaomi phones", 16f, Color.WHITE, bold = true)
                it += text(
                    "HyperOS can kill Forklog while the screen is off. Turn on Autostart for Forklog, and in App info set Battery saver to \"No restrictions\".",
                    14f, MUTED,
                ).spaced(top = 6, bottom = 12)
                val row = LinearLayout(context)
                row.addView(pill("Autostart") { openAutostart() })
                row.addView(pill("Battery") { tryStart(appDetails()) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                it += row
            }
        }

        column += text(
            "Files you send from the PC land in Download/Forklog. Forklog is off until you scan, and turns itself off after 15 idle minutes, when Wi-Fi changes, or when you tap Stop.",
            13f, MUTED,
        ).spaced(top = 16)

        refreshCards()
        return ScrollView(this).apply { addView(column); setBackgroundColor(BG) }
    }

    private fun card(fill: LinearLayout.(LinearLayout) -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(GLASS)
            setStroke(dp(1), GLASS_EDGE)
        }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), 0, dp(8)) }
        fill(this)
    }

    private fun pill(label: String, onClick: () -> Unit) = text(label, 14f, Color.WHITE, bold = true).apply {
        setPadding(dp(16), dp(9), dp(16), dp(9))
        background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            GradientDrawable().apply { cornerRadius = dp(99).toFloat(); setColor(0x1FFFFFFF); setStroke(dp(1), GLASS_EDGE) },
            null,
        )
        setOnClickListener { onClick() }
    }

    private fun styleButton(v: TextView, primary: Boolean) {
        v.setTextColor(if (primary) BG else Color.WHITE)
        v.background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                if (primary) setColor(ACCENT) else { setColor(0x33F87171); setStroke(dp(1), 0x66F87171) }
            },
            null,
        )
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.15f)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun <T : View> T.spaced(top: Int = 0, bottom: Int = 0): T = apply { setPadding(paddingLeft, dp(top), paddingRight, dp(bottom)) }

    private operator fun LinearLayout.plusAssign(v: View) = addView(v)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val BG = 0xFF0E1116.toInt()
        private const val ACCENT = 0xFF5EEAD4.toInt()
        private const val AMBER = 0xFFFBBF24.toInt()
        private const val MUTED = 0xFF94A3B8.toInt()
        private const val GLASS = 0x14FFFFFF
        private const val GLASS_EDGE = 0x24FFFFFF
    }
}
