package com.mobilerun.portal.skydive

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.MainActivity

/** Requests mic + screen sharing, then starts GeminiLiveService. */
class GeminiStartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val errorMsg = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> getString(R.string.skydive_unsupported)
            !GeminiConfig.hasApiKey(this) -> "请先点 Gemini 设置粘贴 API Key"
            MobilerunAccessibilityService.getInstance() == null -> getString(R.string.skydive_error_accessibility)
            SkydiveState.running -> "请先停止当前 ChatGPT Skydive 通话"
            else -> null
        }
        if (errorMsg != null) {
            Toast.makeText(this, errorMsg, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return finish()
        }
        if (GeminiState.running) return finish()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askToShare()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) return askToShare()
        Toast.makeText(this, R.string.skydive_error_microphone, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun askToShare() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val ask = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(ask, SHARE)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == SHARE && resultCode == RESULT_OK && data != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            GeminiLiveService.start(this, data)
        }
        finish()
    }

    private companion object {
        const val MIC = 1
        const val SHARE = 2
    }
}
