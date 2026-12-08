package com.enzo.entregacont

import java.util.Locale
import java.util.regex.Pattern

class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val px: Int) {
  val width get() = x1 - x0
  val height get() = y1 - y0
}

class Detection(val pill: Box?, val labels: List<Box>)

object ColorDetector {
  private const val CELL = 6

  fun detect(pixels: IntArray, w: Int, h: Int): Detection {
    val gw = w / CELL
    val gh = h / CELL
    val gold = IntArray(gw * gh)
    val green = IntArray(gw * gh)
    val maxY = gh * CELL
    val maxX = gw * CELL

    for (y in 0 until maxY) {
      val rowCell = (y / CELL) * gw
      val rowBase = y * w
      for (x in 0 until maxX) {
        val p = pixels[rowBase + x]
        val r = (p shr 16) and 255
        val g = (p shr 8) and 255
        val b = p and 255
        val mx = maxOf(r, maxOf(g, b))
        val mn = minOf(r, minOf(g, b))
        val d = mx - mn
        if (d == 0 || mx == 0) continue
        val v = mx / 255f
        val s = d.toFloat() / mx
        if (s < 0.30f) continue
        var hue = when (mx) {
          r -> ((g - b).toFloat() / d) % 6f
          g -> (b - r).toFloat() / d + 2f
          else -> (r - g).toFloat() / d + 4f
        }
        if (hue < 0f) hue += 6f
        hue *= 60f
        val cell = rowCell + x / CELL
        if (hue >= 28f && hue <= 75f && s >= 0.30f && v >= 0.55f) gold[cell]++
        else if (hue >= 85f && hue <= 140f && s >= 0.35f && v >= 0.35f) green[cell]++
      }
    }

    val pill = findPill(green, gw, gh, w, h)
    val labels = findLabels(gold, green, gw, gh, w, h)
    return Detection(pill, labels)
  }

  private fun components(
    cnt: IntArray, gw: Int, gh: Int, minPx: Int, dx: Int, dy: Int,
    zx0: Int = 0, zx1: Int = gw, zy0: Int = 0, zy1: Int = gh,
  ): List<Box> {
    val n = gw * gh
    val active = BooleanArray(n)
    for (cy in zy0 until minOf(zy1, gh)) for (cx in zx0 until minOf(zx1, gw)) {
      if (cnt[cy * gw + cx] >= minPx) active[cy * gw + cx] = true
    }
    val parent = IntArray(n) { it }
    fun find(a: Int): Int {
      var x = a
      while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }
      return x
    }
    for (cy in 0 until gh) for (cx in 0 until gw) {
      val i = cy * gw + cx
      if (!active[i]) continue
      for (yy in maxOf(0, cy - dy)..minOf(gh - 1, cy + dy)) {
        for (xx in maxOf(0, cx - dx)..minOf(gw - 1, cx + dx)) {
          val j = yy * gw + xx
          if (j != i && active[j]) {
            val ra = find(i); val rb = find(j)
            if (ra != rb) parent[ra] = rb
          }
        }
      }
    }
    val minX = HashMap<Int, Int>(); val minY = HashMap<Int, Int>()
    val maxX = HashMap<Int, Int>(); val maxY = HashMap<Int, Int>()
    val sum = HashMap<Int, Int>()
    for (cy in 0 until gh) for (cx in 0 until gw) {
      val i = cy * gw + cx
      if (!active[i]) continue
      val r = find(i)
      minX[r] = minOf(minX[r] ?: cx, cx); minY[r] = minOf(minY[r] ?: cy, cy)
      maxX[r] = maxOf(maxX[r] ?: cx, cx); maxY[r] = maxOf(maxY[r] ?: cy, cy)
      sum[r] = (sum[r] ?: 0) + cnt[i]
    }
    val out = ArrayList<Box>()
    for (r in sum.keys) {
      out.add(Box(minX[r]!! * CELL, minY[r]!! * CELL, (maxX[r]!! + 1) * CELL, (maxY[r]!! + 1) * CELL, sum[r]!!))
    }
    return out
  }

  private fun pct(v: Int, p: Int) = v * p / 100

  private fun findPill(green: IntArray, gw: Int, gh: Int, w: Int, h: Int): Box? {
    val comps = components(green, gw, gh, 6, 2, 2, pct(w, 25) / CELL, pct(w, 75) / CELL, pct(h, 65) / CELL, gh)
    var best: Box? = null
    for (b in comps) {
      if (b.width >= 90 && b.height >= 36 && b.px >= 1500 && (best == null || b.px > best.px)) best = b
    }
    val b = best ?: return null
    val padR = b.width * 35 / 100
    return Box(maxOf(0, b.x0 - 8), maxOf(0, b.y0 - 6), minOf(w, b.x1 + padR), minOf(h, b.y1 + 6), b.px)
  }

  private fun findLabels(gold: IntArray, green: IntArray, gw: Int, gh: Int, w: Int, h: Int): List<Box> {
    val blobs = ArrayList<Box>(components(gold, gw, gh, 2, 3, 3))
    for (b in components(green, gw, gh, 2, 3, 3)) {
      val cxp = (b.x0 + b.x1) * 50 / w
      val cyp = (b.y0 + b.y1) * 50 / h
      if (cxp in 25..75 && cyp > 65) continue
      blobs.add(b)
    }
    val res = ArrayList<Box>()
    for (b in blobs) {
      if (b.width !in 60..260 || b.height !in 9..60 || b.px < 40) continue
      val cxp = (b.x0 + b.x1) * 50 / w
      val cyp = (b.y0 + b.y1) * 50 / h
      if (cxp in 24..80 && cyp < 30) continue
      if (cxp < 26 && cyp < 30) continue
      if (cxp < 30 && cyp > 62) continue
      if (cxp > 88 && cyp > 55) continue
      res.add(Box(maxOf(0, b.x0 - 12), maxOf(0, b.y0 - 10), minOf(w, b.x1 + 12), minOf(h, b.y1 + 10), b.px))
    }
    res.sortByDescending { it.px }
    return if (res.size > 5) res.subList(0, 5) else res
  }
}

class FrameObservation(
  val pillVisible: Boolean,
  val pillTexts: List<String>,
  val labelTexts: List<String>,
  val frameLines: List<String>,
)

class DeliveryTracker {
  var bagCount = 0
    private set
  private var totalMoney = 0.0
  private var lastReward = 0.0
  private var carryingBag = false
  private var pickupSeen = false
  private var pillCooldownUntil = 0L

  fun onFrame(obs: FrameObservation, now: Long): Boolean {
    var changed = false

    val allLabels = (obs.labelTexts + obs.frameLines)
      .joinToString(" ")
      .lowercase(Locale.ROOT)
      .replace("á", "a")
      .replace("ã", "a")
      .replace("é", "e")
      .replace("ê", "e")
      .replace("ç", "c")

    val storageVisible = allLabels.contains("armazem") || allLabels.contains("armazen")
    val pickupVisible = allLabels.contains("coleta") || allLabels.contains("colet")

    if (storageVisible && !carryingBag && (pickupSeen || !pickupVisible)) {
      bagCount += 1
      carryingBag = true
      changed = true
    }
    if (!storageVisible && pickupVisible) {
      carryingBag = false
    }
    if (pickupVisible) {
      pickupSeen = true
    }

    if (obs.pillVisible && now >= pillCooldownUntil) {
      val reward = parsePillReward(obs.pillTexts + obs.frameLines)
      if (reward != null && reward > 0.0) {
        totalMoney += reward
        lastReward = reward
        pillCooldownUntil = now + 5500L
        carryingBag = false
        changed = true
      }
    }

    return changed
  }

  private fun parsePillReward(lines: List<String>): Double? {
    for (line in lines) {
      val clean = line.replace(",", ".").trim()
      val eqMatch = Pattern.compile("=\\s*([0-9]+(?:\\.[0-9]+)?)").matcher(clean)
      if (eqMatch.find()) {
        val v = eqMatch.group(1)?.toDoubleOrNull()
        if (v != null && v > 0.0) return v
      }
      val rsMatch = Pattern.compile("(?:r\\$\\s*\\+?|\\+\\s*r\\$\\s*)([0-9]+(?:\\.[0-9]+)?)").matcher(clean.lowercase(Locale.ROOT))
      if (rsMatch.find()) {
        val v = rsMatch.group(1)?.toDoubleOrNull()
        if (v != null && v > 0.0) return v
      }
    }
    return null
  }

  fun moneyText(): String {
    return if (totalMoney % 1.0 == 0.0) {
      "R$ ${totalMoney.toInt()}"
    } else {
      String.format(Locale.US, "R$ %.2f", totalMoney).replace(".", ",")
    }
  }

  fun lastRewardText(): String {
    if (lastReward <= 0.0) return ""
    val formatted = if (lastReward % 1.0 == 0.0) {
      "${lastReward.toInt()}"
    } else {
      String.format(Locale.US, "%.2f", lastReward).replace(".", ",")
    }
    return "Último: +R$ $formatted"
  }
}
