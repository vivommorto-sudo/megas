package mz.megas

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Telephony
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

class UssdService : AccessibilityService() {
    private var ultimo = 0L

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (!Engine.ativo) return
        val pkg = e.packageName?.toString() ?: return
        Engine.visto(pkg)
        if (!(pkg.contains("phone") || pkg.contains("telecom") || pkg.contains("dialer") || pkg.contains("incallui"))) return
        val agora = System.currentTimeMillis()
        if (agora - ultimo < 1200) return
        val raiz = rootInActiveWindow ?: e.source ?: return
        val textos = ArrayList<String>()
        val campos = ArrayList<AccessibilityNodeInfo>()
        val botoes = ArrayList<AccessibilityNodeInfo>()
        percorrer(raiz, textos, campos, botoes)
        val msg = textos.joinToString("\n").trim()
        if (msg.isEmpty()) return
        if (msg == Engine.ultimaResposta) return   // ainda é o ecrã a que já respondemos: espera a resposta nova
        ultimo = agora
        if (Engine.respostas.isNotEmpty() && campos.isNotEmpty()) {
            val r = Engine.respostas.removeAt(0)
            Engine.ultimaResposta = msg
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, r)
            campos[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            achar(botoes, listOf("send", "enviar", "ok", "responder"))?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            Engine.terminar(applicationContext, msg)
            achar(botoes, listOf("ok", "cancel", "cancelar", "fechar"))?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun achar(lista: List<AccessibilityNodeInfo>, nomes: List<String>): AccessibilityNodeInfo? {
        return lista.firstOrNull { (it.text?.toString()?.trim()?.lowercase() ?: "") in nomes }
    }

    private fun percorrer(n: AccessibilityNodeInfo?, t: MutableList<String>, c: MutableList<AccessibilityNodeInfo>, b: MutableList<AccessibilityNodeInfo>) {
        if (n == null) return
        val cls = n.className?.toString() ?: ""
        if (cls.contains("EditText")) c.add(n)
        else if (cls.contains("Button")) b.add(n)
        else if (cls.contains("TextView") && !n.text.isNullOrBlank()) t.add(n.text.toString())
        for (k in 0 until n.childCount) percorrer(n.getChild(k), t, c, b)
    }

    override fun onInterrupt() {}
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        if (msgs.isEmpty()) return
        val de = msgs[0].originatingAddress ?: ""
        val corpo = msgs.joinToString("") { it.messageBody ?: "" }
        Engine.onSms(ctx.applicationContext, de, corpo)
    }
}Servico.kt
