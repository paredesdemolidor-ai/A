package com.fisch.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// =====================================================================
//  CONFIGURAÇÃO (SharedPreferences + cache em memória)
// =====================================================================
object Cfg {
    class Def(val key: String, val label: String, val min: Int, val max: Int, val def: Int)

    val defs = listOf(
        Def("hold", "Tempo de segurar o arremesso (ms)", 500, 3000, 1300),
        Def("shakeDelay", "Delay entre cliques no Agitar (ms)", 40, 400, 80),
        Def("strength", "Sensibilidade / força do toque no minigame (%)", 20, 250, 100),
        Def("mode", "Modo do toque no minigame (1 = pulsos, 0 = segurar [experimental])", 0, 1, 1),
        Def("bias", "Equilíbrio do toque em repouso (%)", 30, 70, 50),
        Def("fps", "Limite de FPS da leitura de tela", 5, 15, 10),
        Def("tol", "Tolerância de cor da detecção", 0, 40, 15),
        Def("castX", "Botão de pesca: posição X (% da largura)", 50, 98, 82),
        Def("castY", "Botão de pesca: posição Y (% da altura)", 30, 95, 70),
        Def("cooldown", "Espera após o minigame (ms)", 500, 4000, 1500),
        Def("watchdog", "Watchdog anti-travamento (s)", 10, 60, 25),
        Def("autoEquip", "Auto-equipar vara (0 = não, 1 = sim)", 0, 1, 0),
        Def("slotX", "Slot da vara: X (% largura; ~77 c/ 9 slots, ~70 c/ 7)", 30, 98, 77),
        Def("slotY", "Slot da vara: Y (% da altura)", 70, 98, 90)
    )

    private val vals = ConcurrentHashMap<String, Int>()

    operator fun get(k: String): Int = vals[k] ?: defs.first { it.key == k }.def

    fun load(c: Context) {
        val s = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        for (d in defs) vals[d.key] = s.getInt(d.key, d.def)
    }

    fun set(c: Context, k: String, v: Int) {
        vals[k] = v
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putInt(k, v).apply()
    }

    fun reset(c: Context) {
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().clear().apply()
        vals.clear()
    }
}

// =====================================================================
//  VISÃO (análise de pixels nativa, só nas regiões de interesse)
// =====================================================================
class Px(private val b: ByteBuffer, val w: Int, val h: Int, private val rs: Int) {
    fun at(x: Int, y: Int): Int {
        val o = y.coerceIn(0, h - 1) * rs + x.coerceIn(0, w - 1) * 4
        return ((b.get(o).toInt() and 255) shl 16) or
            ((b.get(o + 1).toInt() and 255) shl 8) or
            (b.get(o + 2).toInt() and 255)
    }
}

class BarInfo(val l: Int, val r: Int, val top: Int, val marker: Int, val fill: Float)
class ShakeInfo(val x: Int, val y: Int, val r: Int, val votes: Int)

private fun cr(c: Int) = (c shr 16) and 255
private fun cg(c: Int) = (c shr 8) and 255
private fun cb(c: Int) = c and 255
private fun lum(c: Int) = (cr(c) * 3 + cg(c) * 6 + cb(c)) / 10
private fun isWhite(c: Int, m: Int) = cr(c) >= m && cg(c) >= m && cb(c) >= m
private fun chroma(c: Int) = max(cr(c), max(cg(c), cb(c))) - min(cr(c), min(cg(c), cb(c)))
private fun sq(v: Int) = v * v

/** A caixa do minigame fica vermelha/marrom quando o peixe está fora dela. */
private fun isRed(c: Int) = cr(c) >= 85 && cr(c) - cg(c) >= 28 && cr(c) - cb(c) >= 22

/** Maior sequência de pixels brancos na linha y (une buracos de até `gap` px). Retorna [ini, fim] ou [-1,-1]. */
private fun whiteRun(p: Px, y: Int, xa: Int, xb: Int, wm: Int, gap: Int, mode: Int = 0): IntArray {
    var s = -1
    var last = -1
    var bs = -1
    var be = -1
    var x = xa
    while (x <= xb) {
        val c = p.at(x, y)
        if (isWhite(c, wm) || (mode >= 1 && isRed(c)) || (mode == 2 && !(lum(c) <= 62 && chroma(c) <= 28))) {
            if (s < 0) s = x
            last = x
        } else if (s >= 0 && x - last > gap) {
            if (last - s > be - bs) { bs = s; be = last }
            s = -1
        }
        x += 2
    }
    if (s >= 0 && last - s > be - bs) { bs = s; be = last }
    return intArrayOf(bs, be)
}

object Vision {
    @Volatile var lastMarker = -1

    private const val N = 32
    private val COS = FloatArray(N)
    private val SIN = FloatArray(N)
    private val ORDER = IntArray(N)

    init {
        for (i in 0 until N) {
            val a = 2.0 * PI * i / N
            COS[i] = cos(a).toFloat()
            SIN[i] = sin(a).toFloat()
            ORDER[i] = (i * 13) % N // ordem espalhada: rejeita candidatos ruins mais cedo
        }
    }

    /** Barra do minigame: caixa branca + marcador do peixe + progresso. null se a barra não está na tela. */
    fun findBar(p: Px, strict: Boolean = true): BarInfo? {
        val H = p.h
        val cx = p.w / 2
        val wm = 245 - Cfg["tol"]
        val minRun = (0.10f * H).toInt()
        val maxRun = (0.70f * H).toInt()
        val gap = (0.035f * H).toInt()
        val mode = if (strict) 1 else 2 // dentro do minigame a caixa pode ter qualquer cor
        val half = if (strict) 0.44f else 0.405f
        val xa = cx - (half * H).toInt()
        val xb = cx + (half * H).toInt()

        // 1) acha a linha do topo da caixa branca (varredura vertical na ROI)
        var y = (0.76f * H).toInt()
        val yEnd = (0.822f * H).toInt() // abaixo disso começa a hotbar (borda branca = falso positivo)
        var yf = -1
        var run = intArrayOf(-1, -1)
        while (y <= yEnd) {
            val rr = whiteRun(p, y, xa, xb, wm, gap, mode)
            if (rr[0] >= 0 && (rr[1] - rr[0]) in minRun..maxRun) { yf = y; run = rr; break }
            y += 2
        }
        if (yf < 0) return null

        // 2) re-mede as bordas um pouco abaixo (evita os cantos arredondados)
        val yr = yf + max(3, H / 180)
        val r2 = whiteRun(p, yr, xa, xb, wm, gap, mode)
        val l = if (r2[0] >= 0) r2[0] else run[0]
        val r = if (r2[0] >= 0) r2[1] else run[1]

        // 3) corpo da caixa: a borda branca da hotbar é só uma linha fina, a caixa tem altura
        val yb = yf + (0.03f * H).toInt()
        val c1 = p.at(l + 8, yb)
        val c2 = p.at(r - 8, yb)
        fun bodyOk(c: Int) = if (strict) (isWhite(c, wm - 10) || isRed(c)) else !(lum(c) <= 62 && chroma(c) <= 28)
        val ok1 = bodyOk(c1)
        val ok2 = bodyOk(c2)
        if (!ok1 && !ok2) return null
        val bref = if (ok1) c1 else c2

        // 4) trilha escura dos dois lados (só na detecção estrita; dentro do minigame é dispensada)
        if (strict) {
            val yt = yf + max(6, H / 100)
            var ok = 0
            var n = 0
            var x = cx - (0.40f * H).toInt()
            val xe = cx + (0.40f * H).toInt()
            while (x <= xe) {
                if (x < l - 4 || x > r + 4) {
                    n++
                    val c = p.at(x, yt)
                    val mx = max(cr(c), max(cg(c), cb(c)))
                    val mn = min(cr(c), min(cg(c), cb(c)))
                    if (lum(c) <= 140 && mx - mn <= 50) ok++
                }
                x += 3
            }
            if (n < 8 || ok < n * 0.6f) return null
        }

        // 4) marcador do peixe: pixels diferentes do esperado em duas linhas perto do topo
        //    (dentro da caixa = buraco escuro no branco; fora = qualquer coisa que não seja trilha)
        val y1 = yf + max(2, H / 240)
        val y2 = yr
        val maxW = (0.035f * H).toInt()
        val ref = if (lastMarker >= 0) lastMarker else cx
        var found = -1
        var bestD = Int.MAX_VALUE
        var cs = -1
        var ce = -1

        fun close() {
            if (cs >= 0) {
                val wd = ce - cs + 1
                if (wd in 2..maxW) {
                    val m = (cs + ce) / 2
                    val dd = abs(m - ref)
                    if (dd < bestD) { bestD = dd; found = m }
                }
                cs = -1
            }
        }

        fun cand(c: Int, px: Int): Boolean {
            if (px in (l + 3)..(r - 3)) return abs(cr(c) - cr(bref)) + abs(cg(c) - cg(bref)) + abs(cb(c) - cb(bref)) > 70
            if (px < l - 3 || px > r + 3) {
                val mx = max(cr(c), max(cg(c), cb(c)))
                val mn = min(cr(c), min(cg(c), cb(c)))
                return (cb(c) - cr(c) >= 14) || lum(c) > 125 || (mx - mn) > 45
            }
            return false
        }

        var mx0 = cx - (0.41f * H).toInt()
        val mx1 = cx + (0.41f * H).toInt()
        while (mx0 <= mx1) {
            if (cand(p.at(mx0, y1), mx0) && cand(p.at(mx0, y2), mx0)) {
                if (cs < 0) cs = mx0
                ce = mx0
            } else if (cs >= 0 && mx0 - ce > 2) {
                close()
            }
            mx0++
        }
        close()

        // 5) progresso (barra fina abaixo): fração branca a partir da esquerda
        val xl = cx - (0.225f * H).toInt()
        val xr = cx + (0.222f * H).toInt()
        val yp0 = yf + (0.083f * H).toInt()
        var fill = 0f
        for (dy in -3..3) {
            val yy = yp0 + dy
            if (!isWhite(p.at(xl + 3, yy), wm)) continue
            var xx = xl + 3
            var last = xx
            while (xx <= xr) {
                if (isWhite(p.at(xx, yy), wm)) last = xx else if (xx - last > 3) break
                xx++
            }
            val f = (last - xl).toFloat() / (xr - xl)
            if (f > fill) fill = f
        }
        return BarInfo(l, r, yf, found, fill.coerceIn(0f, 1f))
    }

    private fun votes(p: Px, x: Int, y: Int, R: Int, d: Int, mg: Int, need: Int): Int {
        var v = 0
        var miss = 0
        for (k in 0 until N) {
            val i = ORDER[k]
            val ca = COS[i]
            val sa = SIN[i]
            val inL = lum(p.at(x + ((R - d) * ca).toInt(), y + ((R - d) * sa).toInt()))
            val outL = lum(p.at(x + ((R + d) * ca).toInt(), y + ((R + d) * sa).toInt()))
            // miolo escurecido: fora claramente mais claro que dentro
            var hit = outL - inL >= max(mg, outL / 4)
            if (!hit) {
                // fundo escuro: o anel fino tem de ser bem mais claro que os dois lados
                var ringL = 0
                var o = -4
                while (o <= 4) {
                    val l = lum(p.at(x + ((R + o) * ca).toInt(), y + ((R + o) * sa).toInt()))
                    if (l > ringL) ringL = l
                    o += 2
                }
                hit = ringL >= max(inL, outL) + 45
            }
            if (hit) v++ else {
                miss++
                if (miss > N - need) return v
            }
        }
        return v
    }

    /** O miolo do botão tem o texto "AGITAR" claro sobre fundo escuro, numa faixa horizontal central. */
    private fun hasText(p: Px, x: Int, y: Int, R: Int): Boolean {
        val base = IntArray(6)
        val angs = intArrayOf(45, 135, 225, 315, 90, 270)
        for (a in angs.indices) {
            val rad = angs[a] * PI / 180.0
            base[a] = lum(p.at(x + (0.6f * R * cos(rad)).toInt(), y + (0.6f * R * sin(rad)).toInt()))
        }
        base.sort()
        val ref = base[1] // robusto contra o texto da isca por cima
        var cnt = 0
        val hy = (0.2f * R).toInt()
        val hx = (0.78f * R).toInt()
        var yy = -hy
        while (yy <= hy) {
            var xx = -hx
            while (xx <= hx) {
                val l = lum(p.at(x + xx, y + yy))
                if (l >= ref + 55 && l >= 110) cnt++
                xx += 2
            }
            yy += 2
        }
        return cnt >= 12
    }

    /**
     * Botão circular "AGITAR": anel de raio ~0,088*altura, miolo escuro e texto claro.
     * Critério estrito (poucos falsos positivos) mas tolerante a oclusão (18 de 32 ângulos bastam).
     */
    fun findShake(p: Px): ShakeInfo? {
        val H = p.h
        val W = p.w
        val R = (0.088f * H).toInt()
        val d = max(6, (0.011f * H).toInt())
        val mg = max(10, 20 - Cfg["tol"] / 3)
        val need = 20 - Cfg["tol"] / 8
        val step = max(8, H / 52)

        // overlay do bot (margem pequena: só o centro do candidato é excluído)
        val k = if (Bot.realW > 0) W.toFloat() / Bot.realW else 1f
        val e = Bot.excl
        val hasEx = e[2] > 0
        val m = (0.2f * R).toInt()
        val ex0 = (e[0] * k).toInt() - m
        val ey0 = (e[1] * k).toInt() - m
        val ex1 = ((e[0] + e[2]) * k).toInt() + m
        val ey1 = ((e[1] + e[3]) * k).toInt() + m
        // os botões fixos de pesca e pulo também são círculos: ignora só o centro deles
        val fx = (Cfg["castX"] / 100f * W).toInt()
        val fy = (Cfg["castY"] / 100f * H).toInt()
        val jx = fx + (0.146f * H).toInt()
        val jy = fy + (0.153f * H).toInt()
        val er = (0.9f * R).toInt()

        var bx = -1
        var by = -1
        var bv = 0
        val x0 = R + d + 2
        val x1 = W - R - d - 2
        val y0 = R + d + 2
        val y1 = (0.84f * H).toInt()
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val skip = (hasEx && x in ex0..ex1 && y in ey0..ey1) ||
                    (x > W - (0.28f * H).toInt() && y > (0.70f * H).toInt()) ||
                    sq(x - fx) + sq(y - fy) < er * er ||
                    sq(x - jx) + sq(y - jy) < er * er
                if (!skip) {
                    val v = votes(p, x, y, R, d, mg, need)
                    if (v >= need && v > bv && hasText(p, x, y, R)) { bv = v; bx = x; by = y }
                }
                x += step
            }
            y += step
        }
        if (bv < need) return null

        var rx = bx
        var ry = by
        var y2 = by - step
        while (y2 <= by + step) {
            var x2 = bx - step
            while (x2 <= bx + step) {
                val v = votes(p, x2, y2, R, d, mg, 0)
                if (v > bv) { bv = v; rx = x2; ry = y2 }
                x2 += 2
            }
            y2 += 2
        }
        return ShakeInfo(rx, ry, R, bv)
    }

    /** Existe algum slot da hotbar com a borda branca de "selecionado"? */
    fun hotbarSelected(p: Px): Boolean {
        val H = p.h
        val wm = 245 - Cfg["tol"]
        var y = (0.822f * H).toInt()
        val ye = (0.85f * H).toInt()
        while (y <= ye) {
            val rr = whiteRun(p, y, (0.12f * p.w).toInt(), (0.88f * p.w).toInt(), wm, 3)
            val w = rr[1] - rr[0]
            if (rr[0] >= 0 && w >= (0.10f * H).toInt() && w <= (0.19f * H).toInt()) return true
            y += 2
        }
        return false
    }
}

class Dbg {
    @Volatile var barL = -1
    @Volatile var barR = -1
    @Volatile var barTop = -1
    @Volatile var marker = -1
    @Volatile var fill = 0f
    @Volatile var shX = -1
    @Volatile var shY = -1
    @Volatile var tpX = -1
    @Volatile var tpY = -1
}

// =====================================================================
//  MÁQUINA DE ESTADOS DO BOT
// =====================================================================
object Bot {
    private const val PREP = 0
    private const val CASTING = 1
    private const val SHAKE = 2
    private const val MINI = 3
    private const val COOL = 4

    @Volatile var playing = false
    @Volatile var debug = false
    @Volatile var captureOn = false
    @Volatile var status = "Parado"
    @Volatile var caught = 0
    @Volatile var total = 0
    @Volatile var capW = 0
    @Volatile var capH = 0
    @Volatile var realW = 0
    @Volatile var realH = 0
    @Volatile var excl = intArrayOf(0, 0, 0, 0) // x, y, w, h do overlay (px reais)
    val dbg = Dbg()

    private var st = PREP
    private var since = 0L
    private var until = 0L
    private var bar: BarInfo? = null
    private var shake: ShakeInfo? = null
    private var prevShake: ShakeInfo? = null
    private var consumed = false
    private var nextTap = 0L
    private var lastSeen = 0L
    private var lastFill = 0f
    private var noSel = 0
    private var lastTapX = -1
    private var lastTapY = -1
    private var sameCnt = 0
    private var blX = -1
    private var blY = -1
    private var blUntil = 0L
    private val logBuf = java.util.ArrayDeque<String>()
    private var miniFrames = 0
    private var markerFrames = 0
    private var tapsOk = 0
    private var tapsBusy = 0
    private var miniStart = 0L
    private var shakeTaps = 0

    fun log(msg: String) {
        synchronized(logBuf) {
            logBuf.add("%.1f %s".format(SystemClock.uptimeMillis() / 1000f, msg))
            while (logBuf.size > 150) logBuf.removeFirst()
        }
    }

    fun dumpLog(): String = synchronized(logBuf) { logBuf.joinToString("\n") }
    fun clearLog() = synchronized(logBuf) { logBuf.clear() }

    /** true durante o minigame: a leitura sobe para 20 FPS (só lê a barra, é leve). */
    val fast: Boolean get() = playing && st == MINI

    // estado do controlador do minigame
    private var pBc = 0f
    private var pFish = 0f
    private var pT = 0L
    private var vB = 0f
    private var vF = 0f
    private var fishLast = -1f
    private var fishAge = 0

    @Synchronized fun start() {
        playing = true
        st = PREP
        since = SystemClock.uptimeMillis()
        noSel = 0
        status = "Iniciando"
    }

    @Synchronized fun stop() {
        playing = false
        status = "Pausado"
        BotService.inst?.releaseHold()
    }

    @Synchronized fun castDone() {
        if (st == CASTING) {
            st = SHAKE
            since = SystemClock.uptimeMillis()
            nextTap = since + 250
            lastTapX = -1
            sameCnt = 0
            status = "Aguardando agitar"
        }
    }

    private fun toCool(now: Long, ms: Long) {
        st = COOL
        since = now
        until = now + ms
    }

    private fun enterMini(now: Long) {
        st = MINI
        since = now
        lastSeen = now
        lastFill = 0f
        pT = 0L
        vB = 0f
        vF = 0f
        fishLast = -1f
        fishAge = 0
        Vision.lastMarker = -1
        miniFrames = 0
        markerFrames = 0
        tapsOk = 0
        tapsBusy = 0
        miniStart = now
        log("minigame início (agitou $shakeTaps x)")
        shakeTaps = 0
    }

    private fun rx(x: Int) = x * realW.toFloat() / max(1, capW)
    private fun ry(y: Int) = y * realH.toFloat() / max(1, capH)

    /** Regiões onde NUNCA tocamos: HUD do Roblox, hotbar, texto da isca, botões de pesca/pulo e o overlay do bot. */
    private fun blocked(px: Int, py: Int, W: Int, H: Int): Boolean {
        val cx = W / 2
        if (py < (0.14f * H).toInt()) return true
        if (px < (0.26f * H).toInt() && py < (0.42f * H).toInt()) return true
        if (px < (0.20f * H).toInt() && py > (0.75f * H).toInt()) return true
        if (py >= (0.83f * H).toInt()) return true
        if (px >= W - (0.19f * H).toInt() && py >= (0.74f * H).toInt()) return true // clima / nível / moedas
        if (abs(px - cx) <= (0.43f * H).toInt() && py >= (0.665f * H).toInt()) return true
        val fx = Cfg["castX"] / 100f * W
        val fy = Cfg["castY"] / 100f * H
        if (hypot(px - fx, py - fy) < 0.095f * H) return true
        if (hypot(px - (fx + 0.146f * H), py - (fy + 0.153f * H)) < 0.12f * H) return true
        val e = excl
        if (e[2] > 0 && realW > 0) {
            val k = W.toFloat() / realW
            if (px >= (e[0] * k).toInt() - 10 && px <= ((e[0] + e[2]) * k).toInt() + 10 &&
                py >= (e[1] * k).toInt() - 10 && py <= ((e[1] + e[3]) * k).toInt() + 10
            ) return true
        }
        return false
    }

    /** Ponto de toque dentro do círculo que não esteja em região bloqueada. null = não toca. */
    private fun safePoint(s: ShakeInfo, W: Int, H: Int): IntArray? {
        val rr = s.r * 0.62f
        val offs = arrayOf(
            floatArrayOf(0f, 0f), floatArrayOf(0f, -rr), floatArrayOf(-rr, 0f), floatArrayOf(rr, 0f),
            floatArrayOf(-rr * 0.7f, -rr * 0.7f), floatArrayOf(rr * 0.7f, -rr * 0.7f), floatArrayOf(0f, rr)
        )
        for (o in offs) {
            val px = s.x + o[0].toInt()
            val py = s.y + o[1].toInt()
            if (!blocked(px, py, W, H)) return intArrayOf(px, py)
        }
        return null
    }

    private fun analyze(p: Px) {
        if (p.w < p.h) {
            bar = null
            shake = null
            status = "Gire para paisagem"
            return
        }
        consumed = false
        val b = Vision.findBar(p, st != MINI)
        bar = b
        if (b != null && b.marker >= 0) Vision.lastMarker = b.marker
        prevShake = shake
        shake = if (b == null && (debug || (playing && st == SHAKE))) Vision.findShake(p) else null
        if (Cfg["autoEquip"] == 1 && playing && (st == COOL || st == PREP)) {
            noSel = if (Vision.hotbarSelected(p)) 0 else noSel + 1
        }
        val g = dbg
        g.barL = b?.l ?: -1
        g.barR = b?.r ?: -1
        g.barTop = b?.top ?: -1
        g.marker = b?.marker ?: -1
        g.fill = b?.fill ?: 0f
        val sh = shake
        if (sh != null) {
            val pt = safePoint(sh, p.w, p.h)
            g.shX = sh.x; g.shY = sh.y
            g.tpX = pt?.get(0) ?: -1
            g.tpY = pt?.get(1) ?: -1
        } else {
            g.shX = -1; g.shY = -1; g.tpX = -1; g.tpY = -1
        }
    }

    /**
     * Modo 1 (padrão): pulsos de toque proporcionais ao erro, igual à versão que acompanhava o peixe.
     * Modo 0 (experimental): segura o dedo com traço contínuo.
     */
    private fun control(b: BarInfo, now: Long, s: BotService) {
        val bw = max(1f, (b.r - b.l).toFloat())
        val bc = (b.l + b.r) / 2f
        if (b.marker >= 0) { fishLast = b.marker.toFloat(); fishAge = 0 } else fishAge++
        val fish = if (fishLast >= 0f) fishLast else bc
        val dt = ((now - pT) / 1000f).coerceIn(0.03f, 0.3f)
        if (pT != 0L) {
            vB = 0.6f * vB + 0.4f * ((bc - pBc) / bw / dt)
            vF = 0.6f * vF + 0.4f * ((fish - pFish) / bw / dt)
        }
        pBc = bc
        pFish = fish
        pT = now
        miniFrames++
        if (b.marker >= 0) markerFrames++
        val k = Cfg["strength"] / 100f
        val bias = Cfg["bias"] / 100f

        if (Cfg["mode"] == 0) {
            val look = 0.18f * k
            val thr = (50 - Cfg["bias"]) / 100f
            val ep = (fish - bc) / bw + look * (vF - vB)
            s.setHold(fishAge <= 8 && ep > thr, realW * 0.68f, realH * 0.33f)
        } else {
            val duty = if (fishAge > 8) bias
            else (bias + (1.4f * (fish - bc) / bw + 0.35f * (vF - vB)) * k).coerceIn(0f, 1f)
            val period = 1000f / max(1, Cfg["fps"])
            val ms = (duty * period).toLong()
            if (ms >= 15) {
                if (s.tap(realW * 0.5f, realH * 0.40f, if (duty > 0.93f) (period + 30).toLong() else ms)) tapsOk++ else tapsBusy++
            }
        }
    }

    @Synchronized fun onFrame(p: Px?, now: Long) {
        if (p != null) analyze(p)
        if (!playing) return
        if (capW == 0) return
        val s = BotService.inst
        if (s == null) {
            status = "Acessibilidade desligada"
            return
        }
        s.unstick(now)
        val b = bar

        // Watchdog: preso em um estado por tempo demais -> toque de reset e recomeça
        val limit = Cfg["watchdog"] * 1000L * (if (st == MINI) 2 else 1)
        if ((st == CASTING || st == SHAKE || st == MINI) && now - since > limit) {
            log("watchdog no estado $st")
            status = "Watchdog: reiniciando"
            s.releaseHold()
            s.forceFree()
            s.tap(Cfg["castX"] / 100f * realW, Cfg["castY"] / 100f * realH, 60)
            toCool(now, 1500)
            return
        }

        when (st) {
            PREP -> {
                if (b != null) { enterMini(now); return }
                if (Cfg["autoEquip"] == 1 && noSel >= 3) {
                    if (s.tap(Cfg["slotX"] / 100f * realW, Cfg["slotY"] / 100f * realH, 60)) {
                        noSel = 0
                        status = "Equipando vara"
                        toCool(now, 900)
                    }
                    return
                }
                status = "Arremessando"
                log("arremessando")
                val ok = s.tap(
                    Cfg["castX"] / 100f * realW,
                    Cfg["castY"] / 100f * realH,
                    Cfg["hold"].toLong()
                ) { castDone() }
                if (ok) { st = CASTING; since = now }
            }

            CASTING -> status = "Arremessando"

            SHAKE -> {
                if (b != null) { enterMini(now); return }
                status = "Agitando"
                val sh = shake
                if (sh != null && !consumed && now >= nextTap) {
                    val pt = safePoint(sh, capW, capH)
                    val tl = 0.04f * capH
                    val ignored = now < blUntil && hypot((sh.x - blX).toFloat(), (sh.y - blY).toFloat()) < tl
                    if (pt != null && !ignored && s.tap(rx(pt[0]), ry(pt[1]), 50)) {
                        consumed = true
                        shakeTaps++
                        nextTap = now + Cfg["shakeDelay"]
                        val same = lastTapX >= 0 &&
                            hypot((pt[0] - lastTapX).toFloat(), (pt[1] - lastTapY).toFloat()) < tl
                        if (same) sameCnt++ else { sameCnt = 0; since = now } // só "ganha tempo" se o botão mudou de lugar
                        lastTapX = pt[0]
                        lastTapY = pt[1]
                        if (sameCnt >= 4) { // tocando sempre no mesmo ponto sem efeito: ignora esse ponto por 8 s
                            blX = sh.x; blY = sh.y; blUntil = now + 8000; sameCnt = 0
                        }
                    }
                }
            }

            MINI -> {
                status = "Minigame"
                if (b != null) {
                    lastSeen = now
                    lastFill = b.fill
                    if (b.marker < 0) status = "Minigame · sem marcador"
                    if (p != null) control(b, now, s)
                } else {
                    s.releaseHold()
                    if (now - lastSeen > 900) {
                        total++
                        if (lastFill >= 0.7f) caught++
                        log("fim minigame: ${(now - miniStart) / 1000f}s frames=$miniFrames marcador=${if (miniFrames > 0) markerFrames * 100 / miniFrames else 0}% taps=$tapsOk ocupado=$tapsBusy progresso=${(lastFill * 100).toInt()}%")
                        status = "Fim do minigame"
                        toCool(now, Cfg["cooldown"].toLong())
                    }
                }
            }

            COOL -> {
                if (b != null) { enterMini(now); return }
                if (status != "Equipando vara") status = "Aguardando"
                if (now >= until) { st = PREP; since = now }
            }
        }
    }
}

// =====================================================================
//  SERVIÇO DE ACESSIBILIDADE: gestos + bolinha flutuante + calibração
// =====================================================================
class BotService : AccessibilityService() {
    companion object {
        @Volatile var inst: BotService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var root: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private var panel: LinearLayout? = null
    private var tvStatus: TextView? = null
    private var tvCount: TextView? = null
    private var btnPlay: Button? = null
    private var dbgView: DebugView? = null
    private var wl: PowerManager.WakeLock? = null

    @Volatile private var busy = false
    @Volatile private var busySince = 0L
    @Volatile private var busyMs = 0L

    override fun onServiceConnected() {
        inst = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        Cfg.load(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        hideOverlay()
        Bot.stop()
        inst = null
        return super.onUnbind(intent)
    }

    // ---------- gestos (um por vez) ----------
    fun tap(x: Float, y: Float, ms: Long, done: (() -> Unit)? = null): Boolean {
        if (busy || holdActive || stroke != null) return false
        busy = true
        busySince = SystemClock.uptimeMillis()
        busyMs = ms
        main.post {
            try {
                val path = Path().apply { moveTo(x, y) }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, max(1L, ms)))
                    .build()
                val ok = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        busy = false
                        done?.invoke()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        busy = false
                        done?.invoke()
                    }
                }, main)
                if (!ok) busy = false
            } catch (e: Exception) {
                busy = false
            }
        }
        return true
    }

    fun unstick(now: Long) {
        if (busy && now - busySince > busyMs + 300) busy = false
    }

    // ---------- segurar o dedo (minigame): traço contínuo em segmentos curtos ----------
    private var stroke: GestureDescription.StrokeDescription? = null
    private var holdWanted = false
    private var holdActive = false
    private var hx = 0f
    private var hy = 0f

    fun setHold(want: Boolean, x: Float, y: Float) {
        main.post {
            holdWanted = want
            hx = x
            hy = y
            pump()
        }
    }

    fun releaseHold() {
        main.post {
            holdWanted = false
            pump()
        }
    }

    private fun pump() {
        if (holdActive) return
        val cur = stroke
        if (cur == null && !holdWanted) return
        try {
            val path = Path().apply { moveTo(hx, hy) }
            val ending = cur != null && !holdWanted
            val next = if (cur == null) {
                GestureDescription.StrokeDescription(path, 0L, 60L, true)
            } else if (holdWanted) {
                cur.continueStroke(path, 0L, 60L, true)
            } else {
                cur.continueStroke(path, 0L, 10L, false)
            }
            holdActive = true
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(next).build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        holdActive = false
                        stroke = if (ending) null else next
                        pump()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        holdActive = false
                        stroke = null
                    }
                }, main
            )
            if (!ok) {
                holdActive = false
                stroke = null
            }
        } catch (e: Exception) {
            holdActive = false
            stroke = null
        }
    }

    fun forceFree() {
        busy = false
        holdActive = false
        stroke = null
        holdWanted = false
    }

    // ---------- WakeLock ----------
    private fun acquireWake() {
        if (wl == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fisch:bot")
        }
        if (wl?.isHeld == false) wl?.acquire()
    }

    private fun releaseWake() {
        if (wl?.isHeld == true) wl?.release()
    }

    // ---------- overlay flutuante ----------
    private val tick = object : Runnable {
        override fun run() {
            val r = root ?: return
            val params = lp ?: return
            tvStatus?.text = "Status: ${Bot.status}"
            tvCount?.text = "🐟 ${Bot.caught} pescados · ${Bot.total} minigames"
            btnPlay?.text = if (Bot.playing) "⏸ Pause" else "▶ Play"
            Bot.excl = intArrayOf(params.x, params.y, r.width, r.height)
            main.postDelayed(this, 400)
        }
    }

    private fun togglePlay() {
        if (Bot.playing) {
            Bot.stop()
            releaseWake()
        } else {
            if (!Bot.captureOn) {
                Toast.makeText(this, "Permita a captura de tela no app primeiro", Toast.LENGTH_LONG).show()
                return
            }
            Cfg.load(this)
            Bot.start()
            acquireWake()
            panel?.visibility = View.GONE // o painel aberto cobre parte da tela e atrapalha a leitura
        }
    }

    fun showOverlay() {
        if (root != null) return
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val r = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val bubble = TextView(this).apply {
            text = "🎣"
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEE0E7490.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }

        val tvS = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f }
        val tvC = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, dp(2), 0, dp(6))
        }
        val play = Button(this).apply {
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minHeight = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { togglePlay() }
        }
        val close = Button(this).apply {
            text = "✖ Fechar"
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minHeight = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                Bot.stop()
                releaseWake()
                hideOverlay()
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(play)
            addView(close)
        }
        val pn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xE6111827.toInt())
            }
            addView(tvS)
            addView(tvC)
            addView(row)
        }
        r.addView(bubble)
        r.addView(pn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(90)
        }

        var ox = 0
        var oy = 0
        var dx = 0f
        var dy = 0f
        var moved = false
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    ox = params.x; oy = params.y; dx = e.rawX; dy = e.rawY; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val ddx = e.rawX - dx
                    val ddy = e.rawY - dy
                    if (abs(ddx) > 10 || abs(ddy) > 10) moved = true
                    if (moved) {
                        params.x = ox + ddx.toInt()
                        params.y = oy + ddy.toInt()
                        wm.updateViewLayout(r, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) pn.visibility = if (pn.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    true
                }
                else -> false
            }
        }

        root = r
        lp = params
        panel = pn
        tvStatus = tvS
        tvCount = tvC
        btnPlay = play
        wm.addView(r, params)
        main.post(tick)
    }

    fun hideOverlay() {
        main.removeCallbacks(tick)
        root?.let {
            try { wm.removeView(it) } catch (e: Exception) { }
        }
        root = null
        lp = null
        Bot.excl = intArrayOf(0, 0, 0, 0)
        hideDebug()
    }

    // ---------- calibração (mostra as áreas de leitura) ----------
    private val dbgOff = Runnable { hideDebug() }

    fun toggleDebug() {
        if (dbgView != null) hideDebug() else showDebug()
    }

    private fun showDebug() {
        val v = DebugView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(v, params)
        dbgView = v
        Bot.debug = true
        main.removeCallbacks(dbgOff)
        main.postDelayed(dbgOff, 30000)
    }

    private fun hideDebug() {
        main.removeCallbacks(dbgOff)
        dbgView?.let {
            try { wm.removeView(it) } catch (e: Exception) { }
        }
        dbgView = null
        Bot.debug = false
    }
}

/** Desenha as ROIs e o que foi detectado. Só usa marcas fora das linhas de leitura (não se auto-detecta). */
class DebugView(c: Context) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        val cw = Bot.capW
        val ch = Bot.capH
        if (cw == 0 || ch == 0) return
        val sx = width.toFloat() / cw
        val sy = height.toFloat() / ch
        val H = ch
        val cx = cw / 2
        val g = Bot.dbg

        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        p.color = 0xAA00E5FF.toInt()
        cv.drawRect((cx - 0.43f * H) * sx, 0.75f * H * sy, (cx + 0.43f * H) * sx, 0.88f * H * sy, p)

        fun cross(x: Float, y: Float, color: Int, label: String) {
            p.style = Paint.Style.STROKE
            p.color = color
            cv.drawLine(x - 22, y, x + 22, y, p)
            cv.drawLine(x, y - 22, x, y + 22, p)
            p.style = Paint.Style.FILL
            p.textSize = 28f
            cv.drawText(label, x + 26, y - 8, p)
        }

        cross(Cfg["castX"] / 100f * width, Cfg["castY"] / 100f * height, 0xFFFF4DD2.toInt(), "Pesca")
        if (Cfg["autoEquip"] == 1) {
            cross(Cfg["slotX"] / 100f * width, Cfg["slotY"] / 100f * height, 0xFFFFA726.toInt(), "Slot vara")
        }

        fun tri(x: Float, y: Float, color: Int) {
            val t = Path()
            t.moveTo(x - 14, y - 22)
            t.lineTo(x + 14, y - 22)
            t.lineTo(x, y)
            t.close()
            p.style = Paint.Style.FILL
            p.color = color
            cv.drawPath(t, p)
        }

        var info = "Barra: não detectada"
        if (g.barL >= 0) {
            val ty = (g.barTop - 0.03f * H) * sy
            tri(g.barL * sx, ty, 0xFF4ADE80.toInt())
            tri(g.barR * sx, ty, 0xFF4ADE80.toInt())
            if (g.marker >= 0) tri(g.marker * sx, ty, 0xFFFF3B30.toInt())
            info = "Barra OK · marcador ${if (g.marker >= 0) "ok" else "?"} · progresso ${(g.fill * 100).toInt()}%"
        }
        if (g.shX >= 0) {
            cross(g.shX * sx, g.shY * sy, 0xFFFFEB3B.toInt(), "Agitar")
            p.style = Paint.Style.FILL
            if (g.tpX >= 0) {
                p.color = 0xFF00E5FF.toInt()
                cv.drawCircle(g.tpX * sx, g.tpY * sy, 9f, p)
            }
        }
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        p.textSize = 30f
        cv.drawText("CALIBRAÇÃO · ${Bot.status} · $info", 24f, 40f, p)
        postInvalidateDelayed(120)
    }
}

// =====================================================================
//  SERVIÇO DE CAPTURA (MediaProjection, foreground) + loop de leitura
// =====================================================================
class CaptureService : Service() {
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var ht: HandlerThread? = null
    private var h: Handler? = null
    @Volatile private var running = false
    private var cw = 0
    private var ch = 0
    private var lastCheck = 0L
    private var lastCfg = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        teardown()
        startFg()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data)
            proj = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))

            val t = HandlerThread("bot-vision", android.os.Process.THREAD_PRIORITY_BACKGROUND)
            t.start()
            ht = t
            h = Handler(t.looper)

            val rs = realSize()
            val (w, hh) = scaled(rs)
            cw = w
            ch = hh
            val rd = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
            reader = rd
            vd = mp.createVirtualDisplay(
                "fisch-cap", cw, ch, rs[2],
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rd.surface, null, h
            )
            Bot.realW = rs[0]
            Bot.realH = rs[1]
            Bot.capW = cw
            Bot.capH = ch
            running = true
            Bot.captureOn = true
            Cfg.load(applicationContext)
            h?.post(loop)
        } catch (e: Exception) {
            Bot.status = "Erro na captura: ${e.javaClass.simpleName}"
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "Captura de tela", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "cap")
            .setContentTitle("Fisch Bot")
            .setContentText("Captura de tela ativa")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun realSize(): IntArray {
        val dm = DisplayMetrics()
        val disp = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        disp.getRealMetrics(dm)
        return intArrayOf(dm.widthPixels, dm.heightPixels, dm.densityDpi)
    }

    /** Reduz a captura para ~720 px no lado menor (mesma escala das imagens de referência). */
    private fun scaled(rs: IntArray): Pair<Int, Int> {
        val sc = min(1f, 720f / min(rs[0], rs[1]).toFloat())
        val w = ((rs[0] * sc).toInt() / 2) * 2
        val hh = ((rs[1] * sc).toInt() / 2) * 2
        return Pair(w, hh)
    }

    private fun checkSize() {
        val rs = realSize()
        val (w, hh) = scaled(rs)
        Bot.realW = rs[0]
        Bot.realH = rs[1]
        if (w != cw || hh != ch) {
            val nr = ImageReader.newInstance(w, hh, PixelFormat.RGBA_8888, 2)
            vd?.resize(w, hh, rs[2])
            vd?.surface = nr.surface
            reader?.close()
            reader = nr
            cw = w
            ch = hh
            Bot.capW = w
            Bot.capH = hh
        }
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val t0 = SystemClock.uptimeMillis()
            try {
                step(t0)
            } catch (e: Throwable) {
                Bot.status = "Erro: ${e.javaClass.simpleName}"
            }
            val fpsNow = max(1, Cfg["fps"])
            val interval = 1000L / fpsNow
            val delay = max(10L, interval - (SystemClock.uptimeMillis() - t0))
            h?.postDelayed(this, if (Bot.playing || Bot.debug) delay else 250L)
        }
    }

    private fun step(now: Long) {
        if (now - lastCheck > 1200) { lastCheck = now; checkSize() }
        if (now - lastCfg > 2000) { lastCfg = now; Cfg.load(applicationContext) }
        val img = reader?.acquireLatestImage()
        if (!(Bot.playing || Bot.debug)) {
            img?.close()
            return
        }
        if (img == null) {
            Bot.onFrame(null, now)
            return
        }
        try {
            val pl = img.planes[0]
            Bot.onFrame(Px(pl.buffer, img.width, img.height, pl.rowStride), now)
        } finally {
            img.close()
        }
    }

    private fun teardown() {
        running = false
        h?.removeCallbacksAndMessages(null)
        try { vd?.release() } catch (e: Exception) { }
        try { reader?.close() } catch (e: Exception) { }
        try { proj?.stop() } catch (e: Exception) { }
        ht?.quitSafely()
        vd = null
        reader = null
        proj = null
        ht = null
        h = null
        Bot.captureOn = false
    }

    override fun onDestroy() {
        teardown()
        Bot.playing = false
        super.onDestroy()
    }
}
