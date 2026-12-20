package com.example.shlauncher

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.method.ScrollingMovementMethod
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private var scriptFile: File? = null
    private var process: Process? = null
    private var writer: OutputStream? = null

    private val ui = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val buf = StringBuilder()

    private lateinit var tvStatus: TextView
    private lateinit var tvOutput: TextView
    private lateinit var etInput: EditText
    private lateinit var scroll: ScrollView

    private val ansi = Regex("\u001B(\\[[0-9;?]*[a-zA-Z]|\\][^\u0007\u001B]*(\u0007|\u001B\\\\)|[()][AB012])")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvOutput = findViewById(R.id.tvOutput)
        etInput = findViewById(R.id.etInput)
        scroll = findViewById(R.id.scroll)
        tvOutput.movementMethod = ScrollingMovementMethod()

        findViewById<Button>(R.id.btnSelect).setOnClickListener { pick() }
        findViewById<Button>(R.id.btnRun).setOnClickListener { run() }
        findViewById<Button>(R.id.btnCtrlC).setOnClickListener { writeByte(3) }
        findViewById<Button>(R.id.btnEof).setOnClickListener { writeByte(4) }
        findViewById<Button>(R.id.btnStop).setOnClickListener { stop() }
        findViewById<Button>(R.id.btnSend).setOnClickListener { send() }

        etInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }

        setRunning(false)
    }

    private fun pick() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, REQ_PICK
        )
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_PICK || res != RESULT_OK) return
        val uri = data?.data ?: return

        val abs = tryResolvePath(uri)
        if (abs != null && File(abs).let { it.exists() && it.canRead() }) {
            scriptFile = File(abs)
            ui.post {
                buf.setLength(0); tvOutput.text = ""
                tvStatus.text = "已选择：$abs"
            }
            return
        }

        executor.execute { copyToCache(uri) }
    }

    private fun tryResolvePath(uri: Uri): String? {
        return try {
            val id = DocumentsContract.getDocumentId(uri) ?: return null
            when {
                id.startsWith("raw:") -> id.removePrefix("raw:")
                id.contains(":") -> {
                    val (type, path) = id.split(":", limit = 2)
                    if (type == "primary") "/storage/emulated/0/$path" else null
                }
                else -> null
            }
        } catch (_: Exception) { null }
    }

    private fun copyToCache(uri: Uri) {
        try {
            val out = File(cacheDir, "script.sh")
            contentResolver.openInputStream(uri)?.use { i ->
                FileOutputStream(out).use { i.copyTo(it) }
            } ?: error("无法读取文件")
            scriptFile = out
            ui.post {
                buf.setLength(0); tvOutput.text = ""
                tvStatus.text = "已选择（缓存）：${out.absolutePath}"
            }
        } catch (e: Exception) {
            ui.post { tvStatus.text = "复制失败：${e.message}" }
        }
    }

    private fun run() {
        val file = scriptFile ?: run { tvStatus.text = "请先选择 .sh"; return }
        if (process != null) return

        buf.setLength(0); tvOutput.text = ""
        tvStatus.text = "等待 root 授权..."
        setRunning(true)

        val dir = file.parentFile?.absolutePath ?: "/"
        val inner = "cd ${sq(dir)} && sh ${sq(file.absolutePath)}"
        val cmd = "script -q -c \"${inner.replace("\"", "\\\"")}\" /dev/null"

        executor.execute {
            try {
                val p = ProcessBuilder("su", "-c", cmd)
                    .directory(file.parentFile ?: cacheDir)
                    .redirectErrorStream(true)
                    .start()
                process = p
                writer = p.outputStream
                ui.post { tvStatus.text = "运行中" }

                Thread {
                    try {
                        p.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                            val c = CharArray(512)
                            while (true) {
                                val n = r.read(c)
                                if (n < 0) break
                                val s = String(c, 0, n)
                                ui.post { append(s) }
                            }
                        }
                    } catch (_: Exception) {}

                    val code = try { p.waitFor() } catch (_: Exception) { -1 }
                    ui.post {
                        append("\n[退出码 $code]\n")
                        tvStatus.text = "已结束，退出码 $code"
                        process = null; writer = null
                        setRunning(false)
                    }
                }.start()
            } catch (e: Exception) {
                ui.post {
                    tvStatus.text = "执行失败：${e.message}"
                    process = null; writer = null
                    setRunning(false)
                }
            }
        }
    }

    private fun append(raw: String) {
        var t = ansi.replace(raw, "")
        t = t.replace("\r\n", "\n").replace('\r', '\n')
        buf.append(t)
        tvOutput.text = buf.toString()
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun send() {
        val w = writer ?: return
        val text = etInput.text.toString()
        etInput.setText("")
        append("> $text\n")
        executor.execute {
            try { w.write((text + "\n").toByteArray()); w.flush() } catch (_: Exception) {}
        }
    }

    private fun writeByte(b: Int) {
        val w = writer ?: return
        executor.execute {
            try { w.write(b); w.flush() } catch (_: Exception) {}
        }
        if (b == 3) append("^C\n") else if (b == 4) append("^D\n")
    }

    private fun stop() {
        val p = process ?: return
        val path = scriptFile?.absolutePath ?: ""
        executor.execute {
            try {
                if (path.isNotEmpty()) {
                    val pattern = ("sh " + path).replace("'", "'\\''")
                    val safe = "'$pattern'"
                    Runtime.getRuntime().exec(arrayOf(
                        "su", "-c",
                        "pkill -TERM -f $safe ; sleep 0.2 ; pkill -KILL -f $safe"
                    )).waitFor()
                }
            } catch (_: Exception) {}
        }
        try { p.destroyForcibly() } catch (_: Exception) {}
    }

    private fun setRunning(r: Boolean) {
        findViewById<Button>(R.id.btnRun).isEnabled = !r
        findViewById<Button>(R.id.btnSend).isEnabled = r
        findViewById<Button>(R.id.btnCtrlC).isEnabled = r
        findViewById<Button>(R.id.btnEof).isEnabled = r
        findViewById<Button>(R.id.btnStop).isEnabled = r
        etInput.isEnabled = r
    }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    override fun onDestroy() {
        super.onDestroy()
        stop()
        executor.shutdownNow()
    }

    companion object { private const val REQ_PICK = 1001 }
}
