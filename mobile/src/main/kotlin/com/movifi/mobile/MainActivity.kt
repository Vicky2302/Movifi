package com.movifi.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.protocol.MovifiProtocolConstants

private val MovifiDarkColorScheme = darkColorScheme(
    primary = Color(0xFF4F8EF7),
    background = Color(0xFF0D0F14),
    surface = Color(0xFF161A22),
    onBackground = Color(0xFFE8ECF4),
    onSurface = Color(0xFFE8ECF4)
)

class MainActivity : ComponentActivity() {
    private lateinit var database: MobileDatabase

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        database = MobileDatabase.create(applicationContext)

        setContent {
            MaterialTheme(colorScheme = MovifiDarkColorScheme) {
                MobileFoundationScreen(
                    protocolVersion = MovifiProtocolConstants.PROTOCOL_VERSION,
                    databaseName = database.openHelper.databaseName ?: "movifi_mobile.db"
                )
            }
        }
    }
}

@Composable
fun MobileFoundationScreen(
    protocolVersion: Int,
    databaseName: String
) {
    Scaffold { paddingValues ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Movifi Mobile",
                    style = MaterialTheme.typography.headlineMedium
                )
                Text(
                    text = "Foundation initialized • Protocol v$protocolVersion • DB: $databaseName",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
        }
    }
}
