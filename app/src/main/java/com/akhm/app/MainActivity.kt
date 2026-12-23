package com.akhm.app

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private data class Msg(val role: String, var content: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val history = mutableListOf<Msg>()
    private var modelLoaded = false
    private var isGenerating = false

    private lateinit var statusText: TextView
    private lateinit var loadBtn: Button
    private lateinit var clearBtn: Button
    private lateinit var scrollView: ScrollView
    private lateinit var chatContainer: LinearLayout
    private lateinit var inputBox: EditText
    private lateinit var sendBtn: Button

    private val pickModelLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                copyAndLoadModel(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        val cachedModel = File(filesDir, "active_model.gguf")
        if (cachedModel.exists() && cachedModel.length() > 1024 * 1024) {
            val savedName = getSharedPreferences("akhm", MODE_PRIVATE)
                .getString("model_name", "active_model.gguf") ?: "active_model.gguf"
            loadFromLocalFile(cachedModel, savedName)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        AkhmEngine.nativeStop()
        AkhmEngine.nativeUnload()
        scope.cancel()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun pillBg(colorHex: String, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0A0D"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }

        val title = TextView(this).apply {
            text = "AKHM"
            setTextColor(Color.parseColor("#4ADE80"))
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        loadBtn = Button(this).apply {
            text = "LOAD"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#0A0A0D"))
            background = pillBg("#4ADE80", 8)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                pickModelLauncher.launch(arrayOf("*/*"))
            }
        }

        clearBtn = Button(this).apply {
            text = "CLEAR"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#E5E7EB"))
            background = pillBg("#1F2029", 8)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            setOnClickListener {
                if (!isGenerating) {
                    history.clear()
                    chatContainer.removeAllViews()
                    statusText.text = if (modelLoaded) "Ready (cleared)" else "No model loaded"
                }
            }
        }

        topBar.addView(title)
        topBar.addView(loadBtn)
        topBar.addView(clearBtn)
        root.addView(topBar)

        statusText = TextView(this).apply {
            text = "Tap LOAD to select your .gguf model"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(statusText)

        // Chat area
        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }

        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        scrollView.addView(chatContainer)
        root.addView(scrollView)

        // Bottom input row
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(8), 0, 0)
        }

        inputBox = EditText(this).apply {
            hint = "Message..."
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.parseColor("#F3F4F6"))
            background = pillBg("#16171F", 12)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = dp(8) }
        }

        sendBtn = Button(this).apply {
            text = "SEND"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#0A0A0D"))
            background = pillBg("#4ADE80", 12)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                if (isGenerating) {
                    AkhmEngine.nativeStop()
                } else {
                    sendMessage()
                }
            }
        }

        inputRow.addView(inputBox)
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        setContentView(root)
    }

    private fun queryFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return "model.gguf"
    }

    private fun copyAndLoadModel(uri: Uri) {
        val name = queryFileName(uri)
        statusText.text = "Importing $name to private storage..."
        loadBtn.isEnabled = false

        scope.launch {
            val dest = File(filesDir, "active_model.gguf")
            val ok = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(dest).use { out ->
                            val buf = ByteArray(1024 * 1024)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                out.write(buf, 0, read)
                            }
                            out.flush()
                        }
                    } ?: return@withContext false
                    true
                } catch (e: Exception) {
                    false
                }
            }
            if (ok) {
                getSharedPreferences("akhm", MODE_PRIVATE).edit()
                    .putString("model_name", name).apply()
                loadFromLocalFile(dest, name)
            } else {
                statusText.text = "Failed to read file. Pick a .gguf file."
                loadBtn.isEnabled = true
            }
        }
    }

    private fun loadFromLocalFile(file: File, displayName: String) {
        statusText.text = "Loading $displayName (no mmap)..."
        loadBtn.isEnabled = false

        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                AkhmEngine.nativeLoad(
                    modelPath = file.absolutePath,
                    nCtx = 4096,
                    nThreads = threads,
                    temp = 0.1f,
                    topK = 50,
                    repeatPenalty = 1.1f
                )
            }
            modelLoaded = ok
            loadBtn.isEnabled = true
            statusText.text = if (ok) {
                "Ready · $displayName · ${threads}t"
            } else {
                "Load failed (unsupported or corrupt GGUF)"
            }
        }
    }

    private fun addBubble(isUser: Boolean, initialText: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isUser) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val tv = TextView(this).apply {
            text = initialText
            setTextColor(Color.parseColor("#F3F4F6"))
            textSize = 15f
            setTextIsSelectable(true)
            background = pillBg(if (isUser) "#1E3A2F" else "#16171F", 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.86).toInt()
        }

        row.addView(tv)
        chatContainer.addView(row)
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
        return tv
    }

    private fun buildPrompt(): String {
        val sb = StringBuilder()
        for (m in history) {
            if (m.role == "user") {
                sb.append("<|im_start|>user\n").append(m.content).append("<|im_end|>\n")
            } else {
                sb.append("<|im_start|>assistant\n").append(m.content).append("<|im_end|>\n")
            }
        }
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    private fun sendMessage() {
        val text = inputBox.text.toString().trim()
        if (text.isEmpty() || !modelLoaded || isGenerating) {
            if (!modelLoaded) statusText.text = "Load a .gguf model first"
            return
        }

        inputBox.setText("")
        history.add(Msg("user", text))
        addBubble(true, text)

        val assistantMsg = Msg("assistant", "")
        history.add(assistantMsg)
        val assistantView = addBubble(false, "...")

        val prompt = buildPrompt()
        isGenerating = true
        sendBtn.text = "STOP"
        sendBtn.background = pillBg("#EF4444", 12)
        statusText.text = "Generating..."

        scope.launch {
            val streamBuf = ByteArrayOutputStream()
            val tps = withContext(Dispatchers.IO) {
                AkhmEngine.nativeGenerate(
                    prompt = prompt,
                    maxTokens = 768,
                    callback = object : TokenCallback {
                        override fun onTokenUtf8(bytes: ByteArray) {
                            streamBuf.write(bytes)
                            val snapshot = streamBuf.toString(Charsets.UTF_8.name())
                            runOnUiThread {
                                assistantMsg.content = snapshot
                                assistantView.text = snapshot
                                scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
                            }
                        }
                    }
                )
            }
            isGenerating = false
            sendBtn.text = "SEND"
            sendBtn.background = pillBg("#4ADE80", 12)
            statusText.text = if (tps > 0f) {
                String.format("%.1f tok/s · ready", tps)
            } else {
                "Ready"
            }
        }
    }
}
