package com.ytdlp.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import com.ytdlp.android.ui.LiveDiagScreen
import com.ytdlp.android.ui.ThemePrefs
import com.ytdlp.android.ui.YtdlpTheme
import com.ytdlp.android.ui.tone

/** 实况格式诊断页宿主，独立 Activity，用完返回即可。 */
class LiveDiagActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val themeMode = ThemePrefs.load(this)

        setContent {
            YtdlpTheme(mode = themeMode) {
                Scaffold(containerColor = tone.bg) { inner ->
                    LiveDiagScreen(
                        onBack = { finish() },
                        modifier = Modifier.fillMaxSize().padding(inner),
                    )
                }
            }
        }
    }
}
