package com.leo.bookself

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.leo.bookself.design.BookselfTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as BookselfApp
        val prefs = getSharedPreferences("bookself", Context.MODE_PRIVATE)
        setContent {
            var appearance by remember {
                mutableStateOf(prefs.getString("bookself.appearanceMode", "system") ?: "system")
            }
            BookselfTheme(appearanceMode = appearance) {
                BookselfRoot(
                    repository = app.repository,
                    appearanceMode = appearance,
                    onAppearanceMode = { mode ->
                        appearance = mode
                        prefs.edit().putString("bookself.appearanceMode", mode).apply()
                    },
                )
            }
        }
    }
}
