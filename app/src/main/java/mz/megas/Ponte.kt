package mz.megas

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/** Servidor só local (127.0.0.1:8787) que o bot do Termux usa para pedir transferências. */
class BridgeService : Service() {
    companion object { @Volatile var rodando = false }

    private var servidor: ServerSocket? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val canal = "ponte"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(canal, "Ponte com o bot", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, canal)
            .setContentTitle("Megas Auto ligado")
            .setContentText("A espera de pedidos do bot")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)
        if (!rodando) {
            rodando = true
            Thread { ouvir() }.start()
        }
        Engine.say("Ponte ligada (porta 8787)")
        return START_STICKY
    }

    override fun onDestroy() {
        rodando = false
        try { servidor?.close() } catch (e: Exception) { }
        Engine.say("Ponte desligada")
        super.onDestroy()
    }

    private fun ouvir() {
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8787))
            servidor = s
            while (rodando) {
                val c = s.accept()
                Thread { atender(c) }.start()
            }
        } catch (e: Exception) {
            if (rodando) Engine.say("A ponte parou: ${e.message}")
        }
        rodando = false
    }

    private fun atender(s: Socket) {
        try {
            s.soTimeout = 5000
            val rd = BufferedReader(InputStreamReader(s.getInputStream()))
            val linha = rd.readLine() ?: return
            var token = ""
            while (true) {
                val h = rd.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("X-Token:", true)) token = h.substring(8).trim()
            }
            val partes = linha.split(" ")
            val alvo = if (partes.size > 1) partes[1] else "/"
            val caminho = alvo.substringBefore("?")
            val q = HashMap<String, String>()
            alvo.substringAfter("?", "").split("&").forEach { kv ->
                if (kv.isNotEmpty()) q[URLDecoder.decode(kv.substringBefore("="), "UTF-8")] = URLDecoder.decode(kv.substringAfter("=", ""), "UTF-8")
            }
            val res = rota(caminho, q, token)
            val corpo = res.second.toByteArray(Charsets.UTF_8)
            val razao = when (res.first) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 409 -> "Conflict"; 429 -> "Too Many Requests"; else -> "Error" }
            val out = s.getOutputStream()
            out.write(("HTTP/1.1 ${res.first} $razao\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${corpo.size}\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(corpo)
            out.flush()
        } catch (e: Exception) {
        } finally {
            try { s.close() } catch (e: Exception) { }
        }
    }

    private fun js(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            if (c == '"') sb.append("\\\"")
            else if (c == '\\') sb.append("\\\\")
            else if (c < ' ') sb.append(' ')
            else sb.append(c)
        }
        sb.append('"')
        return sb.toString()
    }

    private fun erro(k: String): String = "{\"erro\":" + js(k) + "}"

    private fun rota(caminho: String, q: Map<String, String>, token: String): Pair<Int, String> {
        if (token != Engine.token(this)) return Pair(401, erro("token"))
        if (caminho == "/ping") {
            return Pair(200, "{\"ok\":true,\"ocupada\":" + Engine.ocupado + ",\"hoje\":" + Engine.hoje(this) + ",\"limite\":" + Engine.limite(this) + "}")
        }
        if (caminho == "/status") {
            val t = Engine.jobs[q["id"]?.toIntOrNull() ?: -1] ?: return Pair(404, erro("id"))
            return Pair(200, "{\"estado\":" + js(t.estado) + ",\"msg\":" + js(t.msg) + "}")
        }
        if (caminho == "/cancel") {
            val id = q["id"]?.toIntOrNull() ?: return Pair(400, erro("parametros"))
            Engine.cancelar(id)
            return Pair(200, "{\"ok\":true}")
        }
        if (caminho == "/transfer" || caminho == "/pending") {
            val mb = q["mb"]?.toIntOrNull()
            val num = q["num"] ?: ""
            if (mb == null || mb < 100 || mb > 10240 || !Regex("8[2-7]\\d{7}").matches(num)) return Pair(400, erro("parametros"))
            val comSms = caminho == "/pending"
            val motivo = Engine.preCheck(this, comSms)
            if (motivo != null) return Pair(if (motivo == "limite_diario") 429 else 409, erro(motivo))
            if (!comSms) {
                val t = Engine.novo(mb, num, null, 0.0)
                Engine.adicionarTransferencia(this, t)
                return Pair(200, "{\"id\":" + t.id + "}")
            }
            val ref = q["ref"] ?: ""
            val valor = q["valor"]?.replace(',', '.')?.toDoubleOrNull()
            if (!Regex("[A-Za-z0-9._-]{6,40}").matches(ref) || valor == null || valor <= 0.0) return Pair(400, erro("parametros"))
            val ttl = (q["ttl"]?.toIntOrNull() ?: 1800).coerceIn(60, 3600)
            val antigo = Engine.refs[ref.lowercase()]
            if (antigo != null) return Pair(200, "{\"id\":" + antigo + "}")   // a mesma referência nunca é entregue duas vezes
            val t = Engine.novo(mb, num, ref, valor)
            Engine.refs[ref.lowercase()] = t.id
            Engine.adicionarEspera(this, t, ttl)
            return Pair(200, "{\"id\":" + t.id + "}")
        }
        return Pair(404, erro("rota"))
    }
}
