package ceui.lisa.activities

import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * 显示 EXIF 写入日志的透明对话框 Activity。
 *
 * 调用方通过 [companionLog] 静态字段传入日志文本，本 Activity 在 onCreate
 * 弹出 AlertDialog，用户可「复制」或「关闭」。用于下载流程在 IO 线程无法
 * 直接弹 Dialog 的场景：从 Application context 用 NEW_TASK 启动即可。
 */
class ExifLogActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val msg = companionLog ?: "[EXIF] (no log)"
        companionLog = null

        AlertDialog.Builder(this)
            .setTitle("EXIF 写入日志")
            .setMessage(msg)
            .setPositiveButton("复制") { _, _ ->
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("exif_log", msg))
                finish()
            }
            .setNegativeButton("关闭") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    companion object {
        @Volatile
        @JvmStatic
        var companionLog: String? = null
    }
}
