package mz.megas

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Um pedido de transferência. estado: waiting (à espera do SMS) | queued | running | done | check | failed | expired */
class Trabalho(val id: Int, val mb: Int, val num: String, val ref: String?, val valor: Double) {
    @Volatile var estado = "queued"
    @Volatile var msg = ""
}

object Engine {
    val main = Handler(Looper.getMainLooper())
    val jobs = ConcurrentHashMap<Int, Trabalho>()
    val refs = ConcurrentHashMap<String, Int>()
    private val seq = AtomicInteger(0)
    private val fila = ArrayList<Trabalho>()
    private val espera = ArrayList<Trabalho>()
    val respostas = ArrayList<String>()
    private val usados = HashSet<Int>()
    private val vistos = HashSet<String>()
    private val logs = ArrayList<String>()
    @Volatile var ativo = false
    @Volatile var ocupado = false
    @Volatile var atual: Trabalho? = null
    @Volatile var ultimaResposta = ""
    @Volatile var ui: (() -> Unit)? = null

    fun cfg(ctx: Context): SharedPreferences = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun str(ctx: Context, chave: String, padrao: String): String {
        val v = cfg(ctx).getString(chave, null)
        return if (v.isNullOrBlank()) padrao else v
    }

    fun say(m: String) {
        main.post {
            val hora = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            logs.add(0, "$hora  $m")
            while (logs.size > 40) logs.removeAt(logs.size - 1)
            ui?.invoke()
        }
    }

    fun textoLog(): String = logs.joinToString("\n")

    fun token(ctx: Context): String {
        val p = cfg(ctx)
        var t = p.getString("token", "") ?: ""
        if (t.length < 8) {
            val abc = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val r = SecureRand
