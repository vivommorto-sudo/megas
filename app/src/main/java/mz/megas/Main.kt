package mz.megas

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val raiz = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 80, 40, 40) }

        fun titulo(t: String) {
            raiz.addView(TextView(this).apply { text = t; textSize = 16f; setPadding(0, 30, 0, 6) })
        }
        fun botao(t: String, f: () -> Unit) {
            raiz.addView(Button(this).apply { text = t; setOnClickListener { f() } })
        }
        fun campo(dica: String, chave: String, padrao: String): EditText {
            val e = EditText(this)
            e.hint = dica
            e.setText(Engine.str(this, chave, padrao))
            raiz.addView(e)
            return e
        }

        raiz.addView(TextView(this).apply { text = "Megas Auto"; textSize = 26f })
        val estado = TextView(this).apply { textSize = 15f; setPadding(0, 10, 0, 0) }
        raiz.addView(estado)

        titulo("Preparar (por ordem)")
        botao("1. Ativar Acessibilidade") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        botao("2. Dar permissões (chamadas, SMS, avisos)") {
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.RECEIVE_SMS, Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        botao("3. Tirar limite de bateria") { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        botao("4. Ligar ponte com o bot") { startForegroundService(Intent(this, BridgeService::class.java)) }
        botao("Parar ponte") { stopService(Intent(this, BridgeService::class.java)) }

        titulo("Código para ligar o bot (no privado do bot: .ponte <código>)")
        val codigo = TextView(this).apply { text = Engine.token(this@MainActivity); textSize = 22f }
        raiz.addView(codigo)
        botao("Copiar código") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("codigo", Engine.token(this)))
            Engine.say("Código copiado. No privado do bot escreva: .ponte <código>")
        }

        titulo("USSD da Vodacom")
        val code = campo("Código USSD", "code", "*162#")
        val steps = campo("Respostas separadas por ; (use {MB} e {NUM})", "steps", "8;2;{MB};{NUM}")
        val sucesso = campo("Palavras que mostram sucesso (separadas por vírgula)", "sucesso", "sucesso,efectuad,efetuad,êxito,exito,concluíd,concluid")
        val limite = campo("Máximo de transferências por dia", "limite", "10")

        titulo("SMS de pagamento (nomes dos remetentes, separados por vírgula)")
        val smsM = campo("Remetente do M-Pesa", "smsM", "M-Pesa,MPesa")
        val smsE = campo("Remetente do e-Mola", "smsE", "eMola,e-Mola")

        fun guardar() {
            Engine.cfg(this).edit()
                .putString("code", code.text.toString().trim())
                .putString("steps", steps.text.toString().trim())
                .putString("sucesso", sucesso.text.toString().trim())
                .putString("limite", limite.text.toString().trim())
                .putString("smsM", smsM.text.toString().trim())
                .putString("smsE", smsE.text.toString().trim())
                .apply()
        }
        botao("Guardar configuração") { guardar(); Engine.say("Configuração guardada.") }

        titulo("Teste manual")
        val mb = EditText(this).apply { hint = "MB (100 a 10240)"; inputType = InputType.TYPE_CLASS_NUMBER }
        raiz.addView(mb)
        val num = EditText(this).apply { hint = "Número de destino (9 dígitos)"; inputType = InputType.TYPE_CLASS_PHONE }
        raiz.addView(num)
        botao("Transferir agora") {
            guardar()
            val m = mb.text.toString().toIntOrNull()
            val n = num.text.toString().trim()
            if (m == null || m < 100 || m > 10240 || !Regex("8[2-7]\\d{7}").matches(n)) {
                Engine.say("MB entre 100 e 10240 e número com 9 dígitos (82 a 87).")
            } else {
                val motivo = Engine.preCheck(this, false)
                if (motivo != null) Engine.say("Ainda não dá: $motivo")
                else Engine.adicionarTransferencia(this, Engine.novo(m, n, null, 0.0))
            }
        }

        titulo("Registo")
        val log = TextView(this).apply { textSize = 13f }
        raiz.addView(log)

        fun atualizar() {
            val acc = if (Engine.acessibilidadeLigada(this)) "ligada" else "DESLIGADA"
            val ponte = if (BridgeService.rodando) "ligada" else "DESLIGADA"
            estado.text = "Ponte: $ponte  |  Acessibilidade: $acc  |  Hoje: ${Engine.hoje(this)}/${Engine.limite(this)}"
            log.text = Engine.textoLog()
        }
        Engine.ui = { runOnUiThread { atualizar() } }
        atualizar()
        setContentView(ScrollView(this).apply { addView(raiz) })
    }

    override fun onResume() {
        super.onResume()
        Engine.ui?.invoke()
    }

    override fun onDestroy() {
        Engine.ui = null
        super.onDestroy()
    }
}
