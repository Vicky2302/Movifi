package com.movifi.tv

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.model.BufferConfig

@OptIn(ExperimentalTvMaterial3Api::class)
private val MovifiTvDarkScheme = darkColorScheme(
    primary = Color(0xFF4F8EF7),
    background = Color(0xFF0A0C10),
    surface = Color(0xFF141820),
    onBackground = Color(0xFFE8ECF4),
    onSurface = Color(0xFFE8ECF4)
)

class MainActivity : ComponentActivity() {
    private lateinit var database: TvDatabase

    @OptIn(ExperimentalTvMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        database = TvDatabase.create(applicationContext)
        val defaultBudgetMiB = BufferConfig.DEFAULT_MAX_DISK_CACHE_BYTES / (1024L * 1024L)

        setContent {
            MaterialTheme(colorScheme = MovifiTvDarkScheme) {
                TvFoundationScreen(
                    databaseName = database.openHelper.databaseName ?: "movifi_tv.db",
                    maxCacheMiB = defaultBudgetMiB
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvFoundationScreen(
    databaseName: String,
    maxCacheMiB: Long
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0C10))
            .padding(48.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Movifi TV",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Foundation initialized • DB: $databaseName • Max cache budget: $maxCacheMiB MiB",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}
