package mz.megas

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Notification
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*

class Order(val key: String, val num: String, val mb: Int, val price: Int, val label: String) {
    var paid = false
}

object Engine {
    const val DEFAULT_PKGS = "1 GB=50\n2 GB=100\n5 GB=200\n10 GB=380"
    val orders = mutableListOf<Order>()
    val actions = mutableMapOf<String, Notification.Action>()
    val used = mutableSetOf<Int>()
    val queue = mutableListOf<Order>()
    val replies = mutableListOf<String>()
    val logs = mutableListOf<String>()
    var active = false
    var busy = false
    var current: Order? = null
    var ui: (() -> Unit)? = null

    fun say(m: String) {
        logs.add(0, m)
        if (logs.size > 40) logs.removeAt(logs.size - 1)
        ui?.invoke()
    }

    fun cfg(c: Context) = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun table(c: Context): Map<String, Int> {
        val m = mutableMapOf<String, Int>()
        cfg(c).getString("pkgs", DEFAULT_PKGS)!!.lines().forEach { l ->
            val p = l.split("=")
            if (p.size == 2) {
                val price = p[1].trim().toIntOrNull()
                if (price != null) m[p[0].replace(" ", "").uppercase()] = price
            }
        }
        return m
    }

    fun reply(ctx: Context, key: String, text: String) {
        val a = actions[key]
        if (a == null) { say("Não consigo responder a $key"); return }
        try {
            val ri = a.remoteInputs
            val i = Intent()
            val b = Bundle()
            b.putCharSequence(ri[0].resultKey, text)
            RemoteInput.addResultsToIntent(ri, i, b)
            a.actionIntent.send(ctx, 0, i)
        } catch (e: Exception) {
            say("Falha ao responder: ${e.message}")
        }
    }

    fun enqueue(ctx: Context, o: Order) {
        queue.add(o)
        next(ctx.applicationContext)
    }

    fun next(ctx: Context) {
        if (busy || queue.isEmpty()) return
        if (ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            say("Falta a permissão de chamadas."); return
        }
        val p = cfg(ctx)
        val code = p.getString("code", "")!!.trim()
        if (code.isEmpty()) { say("Falta o código USSD."); return }
        val o = queue.removeAt(0)
        replies.clear()
        p.getString("steps", "")!!.split(";").map { it.trim() }.filter { it.isNotEmpty() }
            .forEach { replies.add(it.replace("{MB}", o.mb.toString()).replace("{NUM}", o.num)) }
        current = o; busy = true; active = true
        say("A transferir ${o.label} para ${o.num}")
        try {
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager)
                .placeCall(Uri.fromParts("tel", code, null), Bundle())
            Handler(Looper.getMainLooper()).postDelayed({
                if (busy && current === o) { active = false; finished(ctx, "Sem resposta da operadora (tempo esgotado)") }
            }, 45000)
        } catch (e: Exception) {
            busy = false; active = false; current = null
            say("Erro ao marcar: ${e.message}")
        }
    }

    fun finished(ctx: Context, msg: String) {
        val o = current
        busy = false; current = null
        say("Operadora: $msg")
        if (o != null && o.key.isNotEmpty())
            reply(ctx, o.key, "Pedido processado (${o.label} para ${o.num}). Resposta da operadora: $msg")
        next(ctx)
    }
}

class UssdService : AccessibilityService() {
    private var lastAction = 0L

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (!Engine.active) return
        val pkg = e.packageName?.toString() ?: return
        if (!pkg.contains("phone") && !pkg.contains("telecom")) return
        val now = System.currentTimeMillis()
        if (now - lastAction < 1500) return
        val root = rootInActiveWindow ?: return
        val texts = mutableListOf<String>()
        val inputs = mutableListOf<AccessibilityNodeInfo>()
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        walk(root, texts, inputs, buttons)
        val msg = texts.joinToString("\n").trim()
        if (msg.isEmpty()) return
        lastAction = now
        if (Engine.replies.isNotEmpty() && inputs.isNotEmpty()) {
            val r = Engine.replies.removeAt(0)
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, r)
            inputs[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            find(buttons, listOf("send", "enviar", "ok", "responder"))?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            Engine.active = false
            find(buttons, listOf("ok", "cancel", "cancelar", "fechar"))?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Engine.finished(applicationContext, msg)
        }
    }

    private fun find(list: List<AccessibilityNodeInfo>, names: List<String>) =
        list.firstOrNull { (it.text?.toString()?.trim()?.lowercase() ?: "") in names }

    private fun walk(n: AccessibilityNodeInfo?, t: MutableList<String>, i: MutableList<AccessibilityNodeInfo>, b: MutableList<AccessibilityNodeInfo>) {
        if (n == null) return
        val cls = n.className?.toString() ?: ""
        when {
            cls.contains("EditText") -> i.add(n)
            cls.contains("Button") -> b.add(n)
            cls.contains("TextView") && !n.text.isNullOrBlank() -> t.add(n.text.toString())
        }
        for (k in 0 until n.childCount) walk(n.getChild(k), t, i, b)
    }

    override fun onInterrupt() {}
}

class NotifService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != "com.whatsapp" && sbn.packageName != "com.whatsapp.w4b") return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return
        val act = n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true }
        if (act != null) Engine.actions[title] = act
        if (!text.contains("Quero o pacote")) return
        val m = Regex("pacote (\\d+) ?(GB|MB) \\((\\d+) MT\\) para o número (8[2-7]\\d{7})").find(text) ?: return
        val qty = m.groupValues[1].toInt()
        val unit = m.groupValues[2]
        val asked = m.groupValues[3].toInt()
        val num = m.groupValues[4]
        val label = "$qty $unit"
        val real = Engine.table(this)[("$qty$unit").uppercase()]
        if (real == null) {
            Engine.say("Pedido de $title recusado: pacote $label não existe na tabela")
            Engine.reply(applicationContext, title, "Esse pacote não está disponível. Pede outro, por favor.")
            return
        }
        if (real != asked) {
            Engine.say("Pedido de $title recusado: preço $asked MT, o certo é $real MT")
            Engine.reply(applicationContext, title, "O preço de $label é $real MT. Faz o pedido outra vez com o preço certo.")
            return
        }
        if (Engine.orders.any { it.key == title && it.num == num && it.price == real && !it.paid }) return
        val mb = if (unit == "GB") qty * 1024 else qty
        Engine.orders.add(Order(title, num, mb, real, label))
        Engine.say("Pedido: $title quer $label ($real MT) para $num")
        val p = Engine.cfg(this)
        val mp = p.getString("payM", "")!!
        val em = p.getString("payE", "")!!
        val how = StringBuilder()
        if (mp.isNotEmpty()) how.append("M-Pesa: $mp")
        if (mp.isNotEmpty() && em.isNotEmpty()) how.append(" ou ")
        if (em.isNotEmpty()) how.append("e-Mola: $em")
        Engine.reply(applicationContext, title,
            "Pedido recebido: $label por $real MT para o número $num. Paga exatamente $real MT por $how e os megas entram automaticamente.")
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        if (msgs.isEmpty()) return
        val from = msgs[0].originatingAddress ?: ""
        val body = msgs.joinToString("") { it.messageBody ?: "" }
        val p = Engine.cfg(ctx)
        val fm = p.getString("smsM", "")!!.trim()
        val fe = p.getString("smsE", "")!!.trim()
        if (fm.isNotEmpty() || fe.isNotEmpty()) {
            val okM = fm.isNotEmpty() && from.contains(fm, true)
            val okE = fe.isNotEmpty() && from.contains(fe, true)
            if (!okM && !okE) return
        }
        val kw = p.getString("kw", "")!!.trim()
        if (kw.isNotEmpty() && !body.contains(kw, true)) return
        if (!Engine.used.add(body.hashCode())) return
        val first = Regex("(\\d+)(?:[.,]\\d+)?\\s*(?:MT|MZN)", RegexOption.IGNORE_CASE).find(body)
        if (first == null) { Engine.say("SMS sem valor em MT: ${body.take(60)}"); return }
        val amount = first.groupValues[1].toInt()
        val c = Engine.orders.filter { !it.paid && it.price == amount }
        when {
            c.size == 1 -> {
                c[0].paid = true
                Engine.say("Pagamento de $amount MT confirmado. A entregar.")
                Engine.enqueue(ctx.applicationContext, c[0])
            }
            c.size > 1 -> Engine.say("Pagamento de $amount MT: há ${c.size} pedidos iguais. Confirma à mão.")
            else -> Engine.say("Pagamento de $amount MT sem pedido correspondente.")
        }
    }
}

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val p = Engine.cfg(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 80, 40, 40) }
        fun field(hint: String, key: String, def: String = "") =
            EditText(this).apply { this.hint = hint; setText(p.getString(key, def)); root.addView(this) }
        fun btn(label: String, f: () -> Unit) =
            Button(this).apply { text = label; setOnClickListener { f() }; root.addView(this) }

        root.addView(TextView(this).apply { text = "Megas Auto"; textSize = 26f })
        btn("1. Ativar Acessibilidade") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        btn("2. Ativar acesso às Notificações") { startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) }
        btn("3. Dar permissões (chamadas e SMS)") {
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.RECEIVE_SMS), 1)
        }

        root.addView(TextView(this).apply { text = "\nTabela de pacotes (um por linha: 5 GB=200)"; textSize = 16f })
        val pkgs = field("Pacotes", "pkgs", Engine.DEFAULT_PKGS).apply { minLines = 4; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
        root.addView(TextView(this).apply { text = "\nUSSD de transferência"; textSize = 16f })
        val code = field("Código USSD (ex: *000#)", "code")
        val steps = field("Respostas separadas por ; (use {MB} e {NUM})", "steps")
        root.addView(TextView(this).apply { text = "\nPagamentos"; textSize = 16f })
        val payM = field("Teu número M-Pesa", "payM")
        val payE = field("Teu número e-Mola", "payE")
        val smsM = field("Remetente SMS do M-Pesa (ex: M-Pesa)", "smsM")
        val smsE = field("Remetente SMS do e-Mola (ex: e-Mola)", "smsE")
        val kw = field("Palavra que aparece no SMS (opcional)", "kw")
        fun save() {
            p.edit().putString("pkgs", pkgs.text.toString()).putString("code", code.text.toString().trim())
                .putString("steps", steps.text.toString()).putString("payM", payM.text.toString().trim())
                .putString("payE", payE.text.toString().trim()).putString("smsM", smsM.text.toString().trim())
                .putString("smsE", smsE.text.toString().trim()).putString("kw", kw.text.toString().trim()).apply()
        }
        btn("4. Guardar configuração") { save(); Engine.say("Configuração guardada.") }

        root.addView(TextView(this).apply { text = "\nTransferência manual (teste)"; textSize = 18f })
        val mb = EditText(this).apply { hint = "MB a enviar"; inputType = InputType.TYPE_CLASS_NUMBER; root.addView(this) }
        val num = EditText(this).apply { hint = "Número de destino"; inputType = InputType.TYPE_CLASS_PHONE; root.addView(this) }
        btn("Transferir agora") {
            if (mb.text.isEmpty() || num.text.isEmpty()) { Engine.say("Preenche MB e número."); return@btn }
            save()
            Engine.enqueue(applicationContext, Order("", num.text.toString().trim(), mb.text.toString().toInt(), 0, "${mb.text} MB"))
        }

        val log = TextView(this).apply { textSize = 14f; setPadding(0, 30, 0, 0); root.addView(this) }
        Engine.ui = { runOnUiThread { log.text = Engine.logs.joinToString("\n") } }
        Engine.ui?.invoke()
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onDestroy() { Engine.ui = null; super.onDestroy() }
}Main.kt
