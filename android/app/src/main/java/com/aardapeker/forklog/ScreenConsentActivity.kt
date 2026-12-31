package com.aardapeker.forklog

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Invisible: shows Android's "Start recording or casting?" dialog and hands the answer to the service. */
class ScreenConsentActivity : ComponentActivity() {
    private val ask = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        startService(
            Intent(this, ForklogService::class.java)
                .setAction(ForklogService.ACTION_SCREEN)
                .putExtra(ForklogService.EXTRA_CODE, result.resultCode)
                .putExtra(ForklogService.EXTRA_DATA, result.data),
        )
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) ask.launch(getSystemService(MediaProjectionManager::class.java)!!.createScreenCaptureIntent())
    }
}
