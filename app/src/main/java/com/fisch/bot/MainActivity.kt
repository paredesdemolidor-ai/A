package com.fisch.bot

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.sin

private fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

private fun Context.roundBg(color: Int, r: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(r).toFloat()
}

// =====================================================================
//  BANNER VETORIAL (desenhado em Canvas, sem imagens)
// =====================================================================
class BannerView(c: Context) : View(c) {
    var active = false
        set(v) {
            field = v
            invalidate()
        }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = resources.displayMetrics.density

        p.shader = LinearGradient(0f, 0f, 0f, h, 0xFF0F3B57.toInt(), 0xFF071B2C.toInt(), Shader.TileMode.CLAMP)
        p.style = Paint.Style.FILL
        cv.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // lua
        p.color = 0xFFE8F1F8.toInt()
        cv.drawCircle(w * 0.80f, h * 0.30f, h * 0.085f, p)

        // ondas
        val cores = intArrayOf(0xFF135B7D.toInt(), 0xFF0E4A68.toInt(), 0xFF0A3850.toInt())
        val path = Path()
        for (i in 0..2) {
            val base = h * (0.60f + i * 0.12f)
            path.reset()
            path.moveTo(0f, h)
            var x = 0f
            while (x <= w) {
                path.lineTo(x, base + sin((x / w) * 6.28f * (2 + i) + i) * h * 0.025f)
                x += 8f
            }
            path.lineTo(w, h)
            path.close()
            p.color = cores[i]
            cv.drawPath(path, p)
        }

        // vara, linha e boia
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.color = 0xFFD9B26F.toInt()
        p.strokeWidth = 4f * d
        cv.drawLine(w * 0.12f, h * 0.80f, w * 0.52f, h * 0.22f, p)
        p.color = 0xFFCFE8F5.toInt()
        p.strokeWidth = 1.5f * d
        cv.drawLine(w * 0.52f, h * 0.22f, w * 0.52f, h * 0.62f, p)
        p.style = Paint.Style.FILL
        p.color = 0xFFEF4444.toInt()
        cv.drawCircle(w * 0.52f, h * 0.62f, 7f * d, p)
        p.color = Color.WHITE
        cv.drawCircle(w * 0.52f, h * 0.62f - 3f * d, 3f * d, p)

        // título
        p.color = Color.WHITE
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 22f * d
        cv.drawText("FISCH AUTO-FISHER", 20f * d, h - 38f * d, p)
        p.typeface = Typeface.DEFAULT
        p.textSize = 12f * d
        p.color = 0xFFB6D4E6.toInt()
        cv.drawText("100% offline · Acessibilidade + captura de tela", 20f * d, h - 18f * d, p)

        // pílula de status (canto superior esquerdo)
        val pill = RectF(16f * d, 28f * d, 124f * d, 56f * d)
        p.color = if (active) 0xFF16A34A.toInt() else 0xFFB91C1C.toInt()
        cv.drawRoundRect(pill, 14f * d, 14f * d, p)
        p.color = Color.WHITE
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 13f * d
        cv.drawText(if (active) "● ATIVO" else "● INATIVO", 30f * d, 47f * d, p)
    }
}

// =====================================================================
//  TELA INICIAL
// =====================================================================
class MainActivity : Activity() {
    private lateinit var banner: BannerView
    private lateinit var tvA: TextView
    private lateinit var tvC: TextView
    private val ui = Handler(Looper.getMainLooper())

    private val refresh = object : Runnable {
        override fun run() {
            val a = BotService.inst != null
            val c = Bot.captureOn
            tvA.text = if (a) "✔ Acessibilidade ativa" else "✖ Acessibilidade desativada"
            tvA.setTextColor(if (a) 0xFF4ADE80.toInt() else 0xFFF87171.toInt())
            tvC.text = if (c) "✔ Captura de tela ativa" else "✖ Captura de tela inativa"
            tvC.setTextColor(if (c) 0xFF4ADE80.toInt() else 0xFFF87171.toInt())
            banner.active = a && c
            ui.postDelayed(this, 800)
        }
    }

    private fun bigBtn(t: String, color: Int, click: () -> Unit) = Button(this).apply {
        text = t
        setTextColor(Color.WHITE)
        textSize = 16f
        isAllCaps = false
        background = roundBg(color, 16)
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply {
            setMargins(dp(20), dp(8), dp(20), dp(8))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.load(this)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }

        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0B1220.toInt()) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // banner + engrenagem
        banner = BannerView(this)
        val top = FrameLayout(this)
        top.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        val gear = TextView(this).apply {
            text = "⚙️"
            textSize = 26f
            gravity = Gravity.CENTER
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        top.addView(
            gear,
            FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(22), dp(12), 0) }
        )
        col.addView(top)

        tvA = TextView(this).apply { textSize = 15f; setPadding(dp(24), dp(16), dp(24), dp(2)) }
        tvC = TextView(this).apply { textSize = 15f; setPadding(dp(24), dp(2), dp(24), dp(10)) }
        col.addView(tvA)
        col.addView(tvC)

        col.addView(bigBtn("1) Ativar Acessibilidade", 0xFF0E7490.toInt()) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Procure \"Fisch Bot\" em Apps instalados e ative. Se estiver bloqueado: Info do app > ⋮ > Permitir configurações restritas.",
                Toast.LENGTH_LONG
            ).show()
        })

        col.addView(bigBtn("2) Permitir Captura de Tela", 0xFF7C3AED.toInt()) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), 1)
            Toast.makeText(this, "Escolha \"Tela inteira\" se o Android perguntar.", Toast.LENGTH_LONG).show()
        })

        col.addView(bigBtn("3) Iniciar Overlay Flutuante", 0xFF16A34A.toInt()) {
            val s = BotService.inst
            if (s == null) {
                Toast.makeText(this, "Ative a acessibilidade primeiro (botão 1).", Toast.LENGTH_LONG).show()
            } else {
                s.showOverlay()
                moveTaskToBack(true)
            }
        })

        val stop = TextView(this).apply {
            text = "Encerrar captura de tela"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(30))
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        }
        col.addView(stop)

        scroll.addView(col)
        setContentView(scroll)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java).putExtra("code", resultCode).putExtra("data", data)
            startForegroundService(i)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresh)
    }
}

// =====================================================================
//  TELA DE CONFIGURAÇÕES AVANÇADAS (⚙️)
// =====================================================================
class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.load(this)

        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0B1220.toInt()) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }

        col.addView(TextView(this).apply {
            text = "Configurações avançadas"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(12))
        })

        for (d in Cfg.defs) {
            val tv = TextView(this).apply {
                setTextColor(0xFFE2E8F0.toInt())
                textSize = 14f
                setPadding(0, dp(14), 0, 0)
            }
            val sb = SeekBar(this)
            sb.max = d.max - d.min
            val cur = Cfg[d.key]
            sb.progress = cur - d.min
            tv.text = "${d.label}: $cur"
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = d.min + progress
                    tv.text = "${d.label}: $v"
                    if (fromUser) Cfg.set(this@SettingsActivity, d.key, v)
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            col.addView(tv)
            col.addView(sb)
        }

        val calib = Button(this).apply {
            text = "Calibrar / ver áreas de leitura (30 s)"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = roundBg(0xFF0E7490.toInt(), 14)
            setOnClickListener {
                val s = BotService.inst
                when {
                    s == null -> Toast.makeText(this@SettingsActivity, "Ative a acessibilidade primeiro.", Toast.LENGTH_LONG).show()
                    !Bot.captureOn -> Toast.makeText(this@SettingsActivity, "Permita a captura de tela primeiro.", Toast.LENGTH_LONG).show()
                    else -> {
                        s.toggleDebug()
                        Toast.makeText(this@SettingsActivity, "Abra o Roblox: as marcações aparecem por 30 s.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        col.addView(calib, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(26) })

        val reset = Button(this).apply {
            text = "Restaurar padrões"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = roundBg(0xFF475569.toInt(), 14)
            setOnClickListener {
                Cfg.reset(this@SettingsActivity)
                Cfg.load(this@SettingsActivity)
                recreate()
            }
        }
        col.addView(reset, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(12) })

        val copy = Button(this).apply {
            text = "Copiar log do último uso"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = roundBg(0xFF7C3AED.toInt(), 14)
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", Bot.dumpLog()))
                Toast.makeText(this@SettingsActivity, "Log copiado. Cole na conversa.", Toast.LENGTH_LONG).show()
            }
        }
        col.addView(copy, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(12) })

        val clear = Button(this).apply {
            text = "Limpar log"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = roundBg(0xFF475569.toInt(), 14)
            setOnClickListener { Bot.clearLog() }
        }
        col.addView(clear, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(12) })

        scroll.addView(col)
        setContentView(scroll)
    }
}
