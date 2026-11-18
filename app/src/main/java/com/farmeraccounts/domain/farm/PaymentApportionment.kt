package com.farmeraccounts.domain.farm

import java.math.BigInteger

/** Monotone rational-ticket apportionment. Never loops once per paise. */
object PaymentApportionment {
    fun cumulative(weights: Map<String, Long>, paidPaise: Long): Map<String, Long> {
        require(weights.isNotEmpty() && weights.size <= 64 && weights.values.all { it > 0L }) { "Invalid allocation weights" }
        val total = weights.values.fold(0L, Math::addExact)
        require(paidPaise in 0..total) { "Paid amount exceeds bill cost" }
        if (paidPaise == 0L) return weights.mapValues { 0L }
        val scale = BigInteger.ONE.shiftLeft(128)
        val paid = BigInteger.valueOf(paidPaise)
        fun count(grid: BigInteger): BigInteger = weights.values.fold(BigInteger.ZERO) { sum, weight ->
            sum.add(grid.multiply(BigInteger.valueOf(weight)).divide(scale))
        }
        var low = BigInteger.ZERO
        var high = scale
        while (low < high) {
            val middle = low.add(high).shiftRight(1)
            if (count(middle) >= paid) high = middle else low = middle.add(BigInteger.ONE)
        }
        val before = low.subtract(BigInteger.ONE)
        val counts = weights.mapValues { (_, weight) -> before.multiply(BigInteger.valueOf(weight)).divide(scale).toLong() }.toMutableMap()
        val selected = counts.values.fold(0L, Math::addExact)
        // Grid spacing 2^-128 is smaller than the gap between distinct fractions whose
        // positive denominators fit Long (gap >= 1/(Long.MAX_VALUE^2) > 2^-126).
        val candidates = weights.keys.filter { counts.getValue(it) < weights.getValue(it) }.sortedWith { a, b ->
            val comparison = BigInteger.valueOf(counts.getValue(a) + 1).multiply(BigInteger.valueOf(weights.getValue(b)))
                .compareTo(BigInteger.valueOf(counts.getValue(b) + 1).multiply(BigInteger.valueOf(weights.getValue(a))))
            if (comparison != 0) comparison else a.compareTo(b)
        }
        val remaining = Math.subtractExact(paidPaise, selected)
        check(remaining in 1..candidates.size.toLong()) { "Apportionment threshold invariant failed" }
        candidates.take(remaining.toInt()).forEach { counts[it] = Math.addExact(counts.getValue(it), 1L) }
        return counts
    }
}
