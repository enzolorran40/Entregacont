package com.enzo.entregacont

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.regex.Pattern

data class DeliveryAuditEvent(
  val timestampMillis: Long,
  val type: String,
  val amountCents: Long,
  val totalCents: Long,
  val bagCount: Int,
)

fun interface DeliveryAuditSink {
  fun append(event: DeliveryAuditEvent)
}

class DeliveryTracker(private val auditSink: DeliveryAuditSink? = null) {
  var bagCount: Int = 0
    private set

  private var totalCents = 0L
  private var lastRewardCents = 0L
  private var candidatePoint: Point? = null
  private var candidateFrames = 0
  private var confirmedPoint: Point? = null
  private var pointAbsentFrames = 0

  private var rewardLatched = false
  private var latchedRewardCents: Long? = null
  private var rewardAbsentFrames = 0
  private var rewardAbsentSince: Long? = null
  private var pendingRewardCents: Long? = null
  private var pendingRewardFrames = 0
  private var lastRewardAcceptedAt = Long.MIN_VALUE
  private var rejectionLoggedForPill = false

  private enum class Point { PICKUP, STORAGE }

  fun onFrame(obs: FrameObservation, now: Long): Boolean {
    var changed = false
    val labels = obs.labelTexts.joinToString(" ")
      .lowercase(Locale.ROOT)
      .normalizePortuguese()

    val pickupVisible = labels.contains("ponto de coleta") ||
      labels.contains("coleta") || labels.contains("coletar")
    val storageVisible = labels.contains("ponto de armazem") ||
      labels.contains("armazem") || labels.contains("armazen")

    val point = when {
      pickupVisible && !storageVisible -> Point.PICKUP
      storageVisible && !pickupVisible -> Point.STORAGE
      else -> null
    }
    changed = updateBagState(point) || changed

    if (obs.pillVisible) {
      rewardAbsentFrames = 0
      rewardAbsentSince = null

      val readings = obs.pillTexts.mapNotNull { parseRewardCents(it) }.distinct()
      val reward = readings.singleOrNull()?.takeIf { it > 0L }
      val isNewValue = reward != null && reward != latchedRewardCents
      val mayConfirm = !rewardLatched || isNewValue

      if (!mayConfirm) {
        pendingRewardCents = null
        pendingRewardFrames = 0
      } else if (reward == null) {
        pendingRewardCents = null
        pendingRewardFrames = 0
        if (!rejectionLoggedForPill) {
          audit("REWARD_OCR_UNCERTAIN", 0L)
          rejectionLoggedForPill = true
        }
      } else if (reward == pendingRewardCents) {
        pendingRewardFrames++

        val cooldownPassed = lastRewardAcceptedAt == Long.MIN_VALUE ||
          (now >= lastRewardAcceptedAt &&
            now - lastRewardAcceptedAt >= REWARD_DUPLICATE_GUARD_MS)

        if (pendingRewardFrames >= REWARD_CONFIRMATION_FRAMES && cooldownPassed) {
          totalCents = safeAdd(totalCents, reward)
          lastRewardCents = reward
          lastRewardAcceptedAt = now
          rewardLatched = true
          latchedRewardCents = reward
          pendingRewardCents = null
          pendingRewardFrames = 0
          rejectionLoggedForPill = false
          audit("REWARD_CONFIRMED", reward)
          changed = true
        }
      } else {
        pendingRewardCents = reward
        pendingRewardFrames = 1
      }
    } else if (rewardLatched) {
      rewardAbsentFrames++
      if (rewardAbsentSince == null) rewardAbsentSince = now

      val absentSince = rewardAbsentSince
      if (rewardAbsentFrames >= 3 && absentSince != null &&
        now >= absentSince &&
        now - absentSince >= REWARD_REARM_ABSENCE_MS
      ) {
        rewardLatched = false
        latchedRewardCents = null
        rewardAbsentFrames = 0
        rewardAbsentSince = null
      }
    } else {
      pendingRewardCents = null
      pendingRewardFrames = 0
      rejectionLoggedForPill = false
    }

    return changed
  }

  private fun updateBagState(point: Point?): Boolean {
    if (point == null) {
      pointAbsentFrames = minOf(pointAbsentFrames + 1, POINT_REARM_ABSENCE_FRAMES)
      if (pointAbsentFrames >= POINT_REARM_ABSENCE_FRAMES) {
        candidatePoint = null
        candidateFrames = 0
        confirmedPoint = null
      }
      return false
    }

    pointAbsentFrames = 0

    if (point == confirmedPoint) {
      candidatePoint = null
      candidateFrames = 0
      return false
    }

    if (point == candidatePoint) {
      candidateFrames++
    } else {
      candidatePoint = point
      candidateFrames = 1
    }

    if (candidateFrames < 2) return false

    confirmedPoint = point
    candidatePoint = null
    candidateFrames = 0

    return when (point) {
      Point.PICKUP -> {
        if (bagCount == 0) {
          bagCount = 1
          audit("BAG_PICKUP_CONFIRMED", 0L)
          true
        } else {
          false
        }
      }

      Point.STORAGE -> {
        if (bagCount > 0) {
          bagCount = 0
          audit("BAG_STORAGE_CONFIRMED", 0L)
          true
        } else {
          false
        }
      }
    }
  }

  internal fun parseRewardCents(raw: String): Long? {
    val text = raw
      .replace('\u00A0', ' ')
      .replace('＝', '=')
      .replace(Regex("\\s+"), " ")
      .trim()

    if (!text.contains("vip", ignoreCase = true)) return null
    if (text.count { it == '=' } != 1) return null

    val match = Pattern.compile("=\\s*([0-9][0-9.,]*)\\s*$").matcher(text)
    if (!match.find()) return null

    val token = match.group(1) ?: return null
    return parseBrazilianAmount(token)
  }

  private fun parseBrazilianAmount(input: String): Long? {
    val value = input.trim()
    if (value.isEmpty() || !value.any { it.isDigit() }) return null

    val brInteger = Regex("\\d{1,3}(?:\\.\\d{3})+")
    val brDecimal = Regex("\\d+,\\d{1,2}")
    val dotDecimal = Regex("\\d+\\.\\d{1,2}")
    val brGroupedDecimal = Regex("\\d{1,3}(?:\\.\\d{3})+,\\d{1,2}")
    val usGroupedDecimal = Regex("\\d{1,3}(?:,\\d{3})+\\.\\d{1,2}")

    val normalized = when {
      value.matches(Regex("\\d+")) -> value
      value.matches(brInteger) -> value.replace(".", "")
      value.matches(brDecimal) -> value.replace(',', '.')
      value.matches(dotDecimal) -> value
      value.matches(brGroupedDecimal) ->
        value.replace(".", "").replace(',', '.')
      value.matches(usGroupedDecimal) -> value.replace(",", "")
      else -> return null
    }

    return try {
      BigDecimal(normalized)
        .setScale(2, RoundingMode.UNNECESSARY)
        .movePointRight(2)
        .longValueExact()
    } catch (_: ArithmeticException) {
      null
    } catch (_: NumberFormatException) {
      null
    }
  }

  private fun safeAdd(current: Long, addition: Long): Long =
    if (Long.MAX_VALUE - current < addition) Long.MAX_VALUE
    else current + addition

  private fun audit(type: String, amountCents: Long) {
    try {
      auditSink?.append(
        DeliveryAuditEvent(
          timestampMillis = System.currentTimeMillis(),
          type = type,
          amountCents = amountCents,
          totalCents = totalCents,
          bagCount = bagCount,
        ),
      )
    } catch (_: Exception) {
      // O histórico é auxiliar; não deve interromper a contagem.
    }
  }

  fun moneyText(): String = "R$ ${formatCents(totalCents)}"

  fun lastRewardText(): String =
    if (lastRewardCents <= 0L) "" else "Último: +R$ ${formatCents(lastRewardCents)}"

  private fun formatCents(cents: Long): String {
    val reais = cents / 100
    val centavos = (cents % 100).toString().padStart(2, '0')
    return if (cents % 100 == 0L) reais.toString() else "$reais,$centavos"
  }

  private fun String.normalizePortuguese(): String = this
    .replace("á", "a").replace("à", "a").replace("ã", "a").replace("â", "a")
    .replace("é", "e").replace("ê", "e")
    .replace("í", "i").replace("ó", "o").replace("ô", "o").replace("õ", "o")
    .replace("ú", "u").replace("ç", "c")

  private companion object {
    const val REWARD_CONFIRMATION_FRAMES = 3
    const val REWARD_DUPLICATE_GUARD_MS = 2_500L
    const val REWARD_REARM_ABSENCE_MS = 1_500L
    const val POINT_REARM_ABSENCE_FRAMES = 3
  }
}
