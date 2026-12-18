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
import androidx.lifecycle.lifecycleScope
import com.leo.bookself.design.BookselfTheme
import kotlinx.coroutines.launch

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
                    updateChecker = app.updateChecker,
                    appearanceMode = appearance,
                    onAppearanceMode = { mode ->
                        appearance = mode
                        prefs.edit().putString("bookself.appearanceMode", mode).apply()
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // 前台被动同步：启动即一次，之后每 ~3 分钟推 pending / 拉记录、计划与 home.json。
        (application as BookselfApp).repository.setForegroundActive(true)
    }

    override fun onStop() {
        (application as BookselfApp).repository.setForegroundActive(false)
        super.onStop()
    }

    /// 启动与每次回到前台都走一遍自动检查；若授权「安装未知应用」后返回，继续拉起系统安装器。
    override fun onResume() {
        super.onResume()
        val checker = (application as BookselfApp).updateChecker
        checker.resumePendingInstallIfPermitted()
        lifecycleScope.launch { checker.checkIfDue() }
    }
}
