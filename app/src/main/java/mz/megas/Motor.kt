package mz.megas

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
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
            val r = SecureRandom()
            t = (1..12).map { abc[r.nextInt(abc.length)] }.joinToString("")
            p.edit().putString("token", t).apply()
        }
        return t
    }

    private fun dia(): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    fun hoje(ctx: Context): Int {
        val p = cfg(ctx)
        return if (p.getString("dia", "") == dia()) p.getInt("n", 0) else 0
    }

    private fun contar(ctx: Context) {
        cfg(ctx).edit().putString("dia", dia()).putInt("n", hoje(ctx) + 1).apply()
    }

    fun limite(ctx: Context): Int = str(ctx, "limite", "10").toIntOrNull() ?: 10

    fun remetentes(ctx: Context): List<String> =
        (str(ctx, "smsM", "M-Pesa,MPesa") + "," + str(ctx, "smsE", "eMola,e-Mola")).split(",").map { it.trim() }.filter { it.isNotEmpty() }

    fun acessibilidadeLigada(ctx: Context): Boolean {
        val v = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return v.contains(ctx.packageName + "/", true)
    }

    /** Devolve o motivo (chave) se a app ainda não pode transferir, ou null se está tudo pronto. */
    fun preCheck(ctx: Context, comSms: Boolean): String? {
        if (ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return "sem_permissao"
        if (!acessibilidadeLigada(ctx)) return "sem_acessibilidade"
        if (hoje(ctx) >= limite(ctx)) return "limite_diario"
        if (comSms && remetentes(ctx).isEmpty()) return "sem_remetente"
        return null
    }

    fun novo(mb: Int, num: String, ref: String?, valor: Double): Trabalho {
        val t = Trabalho(seq.incrementAndGet(), mb, num, ref, valor)
        jobs[t.id] = t
        if (jobs.size > 300) { val velho = jobs.keys.minOrNull(); if (velho != null && velho != t.id) jobs.remove(velho) }
        return t
    }

    private fun fechar(t: Trabalho, estado: String, msg: String) {
        t.estado = estado
        t.msg = msg
        say("Pedido ${t.num} (${t.mb} MB): $estado" + (if (msg.isNotEmpty()) " - " + msg.replace("\n", " ").take(120) else ""))
    }

    /** Transferir já (corre na thread principal). */
    fun adicionarTransferencia(ctx: Context, t: Trabalho) {
        val c = ctx.applicationContext
        main.post { fila.add(t); proximo(c) }
    }

    /** Só transferir quando chegar o SMS real do M-Pesa/e-Mola com esta referência e valor. */
    fun adicionarEspera(ctx: Context, t: Trabalho, ttlSeg: Int) {
        main.post {
            t.estado = "waiting"
            espera.add(t)
            say("A espera do SMS do pagamento ${t.ref} (${t.valor} MT) para ${t.num}")
            main.postDelayed({
                if (t.estado == "waiting") { espera.remove(t); fechar(t, "expired", "Sem SMS de pagamento a tempo") }
            }, ttlSeg * 1000L)
        }
    }

    fun cancelar(id: Int) {
        main.post {
            val t = jobs[id]
            if (t != null && (t.estado == "waiting" || t.estado == "queued")) {
                espera.remove(t); fila.remove(t)
                fechar(t, "failed", "Cancelado")
            }
        }
    }

    fun onSms(ctx: Context, de: String, corpo: String) {
        if (espera.none { it.estado == "waiting" }) return
        val remetenteOk = de.any { it.isLetter() } && remetentes(ctx).any { de.contains(it, true) }
        if (!remetenteOk) { say("SMS ignorado (remetente: $de)"); return }
        if (!usados.add(corpo.hashCode())) return
        val baixo = corpo.lowercase()
        val valores = ArrayList<Double>()
        for (m in Regex("(\\d+(?:[.,]\\d+)?)\\s*(?:mt|mzn)", RegexOption.IGNORE_CASE).findAll(corpo)) {
            val v = m.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (v != null) valores.add(v)
        }
        for (m in Regex("(?:mt|mzn)\\s*(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE).findAll(corpo)) {
            val v = m.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (v != null) valores.add(v)
        }
        for (t in ArrayList(espera)) {
            if (t.estado != "waiting") continue
            val r = t.ref ?: continue
            if (!baixo.contains(r.lowercase())) continue
            if (valores.none { Math.abs(it - t.valor) < 0.01 }) { say("SMS com o ID $r mas valor diferente de ${t.valor} MT"); continue }
            espera.remove(t)
            t.estado = "queued"
            say("Pagamento $r confirmado por SMS. A entregar ${t.mb} MB a ${t.num}")
            fila.add(t)
            proximo(ctx.applicationContext)
        }
    }

    fun visto(pkg: String) {
        if (vistos.add(pkg)) say("Janela de: $pkg")
    }

    fun proximo(ctx: Context) {
        if (ocupado || fila.isEmpty()) return
        val t = fila.removeAt(0)
        val erro = preCheck(ctx, false)
        if (erro != null) { fechar(t, "failed", erro); proximo(ctx); return }
        respostas.clear()
        str(ctx, "steps", "8;2;{MB};{NUM}").split(";").map { it.trim() }.filter { it.isNotEmpty() }
            .forEach { respostas.add(it.replace("{MB}", t.mb.toString()).replace("{NUM}", t.num)) }
        ultimaResposta = ""
        vistos.clear()
        t.estado = "running"
        atual = t; ocupado = true; ativo = true
        contar(ctx)
        say("A transferir ${t.mb} MB para ${t.num}")
        try {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            tm.placeCall(Uri.fromParts("tel", str(ctx, "code", "*162#"), null), Bundle())
            main.postDelayed({
                if (ocupado && atual === t) { terminar(ctx, "") }
            }, 60000L)
        } catch (e: Exception) {
            ocupado = false; ativo = false; atual = null
            fechar(t, "failed", "Erro ao marcar: ${e.message}")
            proximo(ctx)
        }
    }

    private fun classificar(ctx: Context, msg: String): String {
        val baixo = msg.lowercase()
        val maus = listOf("insuficiente", "invalid", "inválid", "erro", "falh", "não foi possível", "nao foi possivel", "limite", "excedeu", "indispon", "tente novamente", "não é possível", "nao e possivel")
        if (maus.any { baixo.contains(it) }) return "failed"
        val bons = str(ctx, "sucesso", "sucesso,efectuad,efetuad,êxito,exito,concluíd,concluid").split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (bons.any { baixo.contains(it) }) return "done"
        return "check"
    }

    /** Fim do USSD: msg vazia = a operadora não respondeu a tempo. */
    fun terminar(ctx: Context, msg: String) {
        val t = atual ?: return
        ocupado = false; ativo = false; atual = null
        if (msg.isEmpty()) fechar(t, "check", "Sem resposta da operadora (tempo esgotado)")
        else fechar(t, classificar(ctx, msg), msg)
        proximo(ctx)
    }
}Motor.kt
