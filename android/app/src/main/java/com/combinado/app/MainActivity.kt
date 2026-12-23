package com.combinado.app

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import android.util.Base64
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest

/** Native Android bridge: real UsageStatsManager + CameraX capture + authenticated API upload. */
class MainActivity : AppCompatActivity() {
    private val http = OkHttpClient()
    private lateinit var root: LinearLayout
    private lateinit var usageText: TextView
    private lateinit var apiBase: EditText
    private lateinit var apiToken: EditText
    private lateinit var cloudProjectNumber: EditText
    private lateinit var challengeId: EditText
    private lateinit var previewView: PreviewView
    private var imageCapture: ImageCapture? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else status("Permissão de câmera negada.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        refreshUsage()
    }

    private fun buildUi() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 28, 24, 24); setBackgroundColor(0xFFF4F3EE.toInt()) }
        root.addView(TextView(this).apply { text = "combinado."; textSize = 27f; setTextColor(0xFF285B45.toInt()); setTypeface(null, 1) })
        root.addView(TextView(this).apply { text = "Integração Android · uso do aparelho e comprovação"; textSize = 13f; setPadding(0, 6, 0, 18) })
        apiBase = field("Endereço da API (https://...)", "https://seu-servidor.example")
        apiToken = field("Token de acesso", "Token do servidor").apply { inputType = 129 }
        cloudProjectNumber = field("Google Cloud project number (Play Integrity)", "Somente números")
        challengeId = field("ID do desafio emitido pelo servidor", "challenge_id")
        root.addView(button("Permitir acesso às estatísticas de uso") { openUsageAccessSettings() })
        root.addView(button("Atualizar tempo por aplicativo") { refreshUsage() })
        usageText = TextView(this).apply { textSize = 12f; setTextColor(0xFF30352F.toInt()); setPadding(0, 10, 0, 12) }
        root.addView(usageText)
        root.addView(button("Enviar resumo de uso ao servidor") { uploadUsageSnapshot() })
        root.addView(button("Verificar integridade do app (Play Integrity)") { requestPlayIntegrity() })
        root.addView(TextView(this).apply { text = "Comprovação por câmera"; textSize = 18f; setTypeface(null, 1); setPadding(0, 22, 0, 8) })
        previewView = PreviewView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 230) }
        root.addView(previewView)
        root.addView(button("Abrir câmera ao vivo") { if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera() else cameraPermission.launch(Manifest.permission.CAMERA) })
        root.addView(button("Capturar e enviar evidência") { captureAndUpload() })
        root.addView(TextView(this).apply { text = "Acesso ao uso é concedido pelo próprio usuário nas configurações do Android. Este módulo não bloqueia aplicativos. A captura precisa estar vinculada a um desafio válido do servidor."; textSize = 11f; setTextColor(0xFF777B72.toInt()); setPadding(0, 18, 0, 0) })
        setContentView(root)
    }

    private fun field(label: String, hint: String): EditText {
        root.addView(TextView(this).apply { text = label; textSize = 11f; setPadding(0, 10, 0, 4) })
        return EditText(this).apply { this.hint = hint; textSize = 13f; singleLine = true; setPadding(12, 8, 12, 8); root.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() }; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 7 } }
    private fun status(message: String) { runOnUiThread { usageText.text = message } }
    private fun apiRoot() = apiBase.text.toString().trim().trimEnd('/')
    private fun token() = apiToken.text.toString().trim()

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun openUsageAccessSettings() {
        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        status("Ative ‘Permitir acesso ao uso’ para Combinado e volte ao aplicativo.")
    }

    private fun usageSnapshot(): Pair<JSONArray, String> {
        val end = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = end; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val start = cal.timeInMillis
        val manager = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val stats = manager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end)
        val aggregate = stats.groupBy { it.packageName }.mapValues { (_, rows) -> rows.sumOf { it.totalTimeInForeground } }.filterValues { it > 0 }.toList().sortedByDescending { it.second }
        val arr = JSONArray()
        aggregate.forEach { (pkg, ms) -> arr.put(JSONObject().put("package_name", pkg).put("foreground_ms", ms)) }
        val pretty = aggregate.take(35).joinToString("\n") { (pkg, ms) ->
            val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
            val mins = ms / 60000
            "• $label — ${mins / 60}h ${mins % 60}min"
        }
        return Pair(arr, pretty.ifBlank { "Nenhum uso retornado pelo Android neste período." })
    }

    private fun refreshUsage() {
        if (!hasUsageAccess()) { status("Acesso às estatísticas ainda não autorizado. Toque em ‘Permitir acesso’. "); return }
        try { usageText.text = usageSnapshot().second } catch (e: Exception) { status("Não foi possível ler o uso: ${e.message}") }
    }

    private fun uploadUsageSnapshot() {
        if (!hasUsageAccess()) { status("Conceda primeiro o acesso às estatísticas de uso."); return }
        if (apiRoot().isBlank() || token().isBlank()) { status("Informe endereço da API e token."); return }
        val (apps, _) = usageSnapshot()
        val body = JSONObject().put("period_start", "local-day-start").put("period_end", "now").put("device_reported_at", System.currentTimeMillis()).put("apps", apps)
        postJson("/v1/usage-snapshot", body) { status("Resumo de uso enviado. O servidor registrou ${apps.length()} aplicativos.") }
    }

    private fun requestPlayIntegrity() {
        val project = cloudProjectNumber.text.toString().trim().toLongOrNull()
        if (project == null || apiRoot().isBlank() || token().isBlank()) {
            status("Informe API, token e número do projeto Google Cloud."); return
        }
        postJson("/v1/integrity/nonce", JSONObject()) { nonceJson ->
            try {
                val nonceData = JSONObject(nonceJson)
                val nonceId = nonceData.getString("nonce_id")
                val nonce = nonceData.getString("nonce")
                val manager = IntegrityManagerFactory.create(applicationContext)
                val request = IntegrityTokenRequest.builder().setCloudProjectNumber(project).setNonce(nonce).build()
                manager.requestIntegrityToken(request)
                    .addOnSuccessListener { response ->
                        val verifyBody = JSONObject().put("nonce_id", nonceId).put("integrity_token", response.token())
                        postJson("/v1/integrity/verify", verifyBody) { verdict -> status("Play Integrity verificado pelo servidor: $verdict") }
                    }
                    .addOnFailureListener { error -> status("Play Integrity não conseguiu emitir token: ${error.message}") }
            } catch (e: Exception) { status("Falha no fluxo Play Integrity: ${e.message}") }
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                cameraProvider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
                status("Câmera ativa. Capture apenas após receber um desafio do servidor.")
            } catch (e: Exception) { status("Falha ao iniciar câmera: ${e.message}") }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureAndUpload() {
        val capture = imageCapture ?: run { status("Abra a câmera antes de capturar."); return }
        val id = challengeId.text.toString().trim()
        if (id.isBlank() || apiRoot().isBlank() || token().isBlank()) { status("Informe API, token e ID do desafio emitido pelo servidor."); return }
        val file = File(cacheDir, "proof-${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, cameraExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                try {
                    val bytes = file.readBytes()
                    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    val body = JSONObject().put("challenge_id", id).put("image_base64", encoded).put("device_sha256", sha)
                    postJson("/v1/evidence", body) { result -> file.delete(); status("Evidência enviada: $result") }
                } catch (e: Exception) { status("Erro ao preparar evidência: ${e.message}") }
            }
            override fun onError(exception: ImageCaptureException) { status("Erro de captura: ${exception.message}") }
        })
    }

    private fun postJson(path: String, json: JSONObject, onSuccess: (String) -> Unit) {
        val req = Request.Builder().url(apiRoot() + path).header("Authorization", "Bearer ${token()}").post(json.toString().toRequestBody("application/json".toMediaType())).build()
        Thread {
            try {
                http.newCall(req).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.isSuccessful) onSuccess(text) else status("Servidor respondeu ${response.code}: $text")
                }
            } catch (e: Exception) { status("Falha de conexão: ${e.message}") }
        }.start()
    }

    override fun onDestroy() { cameraProvider?.unbindAll(); cameraExecutor.shutdown(); super.onDestroy() }
}
