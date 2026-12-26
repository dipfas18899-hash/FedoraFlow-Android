package org.fedoraflow.core.profiler

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.fedoraflow.core.model.CpuCluster

data class ParsedCpuInfo(
    val modelName: String,
    val hardware: String,
    val architecture: String,
    val processorCount: Int,
    val coreIds: List<Int>,
    val implementers: Set<String> = emptySet(),
    val parts: Set<String> = emptySet()
)

data class CpuFreqRange(
    val minMhz: Int,
    val maxMhz: Int,
    val coreSiblings: String = "",
    val relatedCpus: String = ""
) {
    companion object {
        fun fromKhz(
            minFreqKhz: Long,
            maxFreqKhz: Long,
            coreSiblings: String = "",
            relatedCpus: String = ""
        ): CpuFreqRange = CpuFreqRange(
            minMhz = khzToMhz(minFreqKhz),
            maxMhz = khzToMhz(maxFreqKhz),
            coreSiblings = coreSiblings,
            relatedCpus = relatedCpus
        )

        fun khzToMhz(khz: Long): Int {
            if (khz <= 0L) return 0
            return ((khz + 500L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}

data class NativeCpuTopology(
    val info: ParsedCpuInfo,
    val clusters: List<CpuCluster>,
    val configuredCpuCount: Int
)

/**
 * Pure JVM parser for `/proc/cpuinfo`, Linux sysfs cpufreq maps, and the JSON
 * emitted by [NativeHardwareBridge.readCpuTopologyJson].
 */
object CpuInfoParser {
    private const val MAX_CPU_INDEX = 1023
    private val json = Json { ignoreUnknownKeys = true }

    fun parseCpuInfoText(cpuInfoText: String): ParsedCpuInfo {
        var modelName = ""
        var hardware = ""
        var architecture = ""
        val coreIds = linkedSetOf<Int>()
        val implementers = linkedSetOf<String>()
        val parts = linkedSetOf<String>()

        for (rawLine in cpuInfoText.lineSequence()) {
            val separator = rawLine.indexOf(':')
            if (separator <= 0) continue
            val key = rawLine.substring(0, separator).trim().lowercase()
            val value = rawLine.substring(separator + 1).trim()
            if (value.isEmpty()) continue

            when (key) {
                "processor" -> value.toIntOrNull()?.takeIf { it in 0..MAX_CPU_INDEX }?.let(coreIds::add)
                "model name" -> if (modelName.isEmpty()) modelName = value
                "hardware" -> if (hardware.isEmpty()) hardware = value
                "cpu architecture" -> if (architecture.isEmpty()) architecture = value
                "cpu implementer" -> implementers.add(value.lowercase())
                "cpu part" -> parts.add(value.lowercase())
            }
        }

        val sortedCoreIds = coreIds.sorted()
        return ParsedCpuInfo(
            modelName = modelName,
            hardware = hardware,
            architecture = architecture,
            processorCount = sortedCoreIds.size,
            coreIds = sortedCoreIds,
            implementers = implementers,
            parts = parts
        )
    }

    /**
     * Parses Linux sysfs CPU list syntax such as `"0-3"`, `"4-6,7"`, or `"0-3,6-7"`.
     */
    fun parseCpuList(listText: String): List<Int> {
        val trimmed = listText.trim()
        if (trimmed.isEmpty()) return emptyList()

        val result = sortedSetOf<Int>()
        for (token in trimmed.split(',')) {
            val part = token.trim()
            if (part.isEmpty()) continue
            val dash = part.indexOf('-')
            if (dash > 0) {
                val start = part.substring(0, dash).trim().toIntOrNull() ?: continue
                val end = part.substring(dash + 1).trim().toIntOrNull() ?: continue
                if (start < 0 || end < start || end > MAX_CPU_INDEX) continue
                for (i in start..end) {
                    result.add(i)
                }
            } else {
                val single = part.toIntOrNull() ?: continue
                if (single in 0..MAX_CPU_INDEX) {
                    result.add(single)
                }
            }
        }
        return result.toList()
    }

    /**
     * Groups CPU cores into frequency-domain [CpuCluster] entries and classifies
     * cluster roles as `LITTLE`, `BIG`, `PRIME`, or `UNKNOWN`.
     */
    fun buildClusters(
        cpuInfoText: String,
        sysfsFreqByCore: Map<Int, CpuFreqRange>
    ): List<CpuCluster> {
        val parsed = parseCpuInfoText(cpuInfoText)
        val allCoreIds = (parsed.coreIds + sysfsFreqByCore.keys).distinct().sorted()
        if (allCoreIds.isEmpty()) return emptyList()

        val grouped = linkedMapOf<Pair<Int, Int>, MutableList<Int>>()
        for (coreId in allCoreIds) {
            val freq = sysfsFreqByCore[coreId]
            val key = if (freq != null && freq.maxMhz > 0) {
                val safeMin = freq.minMhz.coerceAtLeast(0)
                val safeMax = maxOf(freq.maxMhz, safeMin)
                safeMin to safeMax
            } else {
                0 to 0
            }
            grouped.getOrPut(key) { mutableListOf() }.add(coreId)
        }

        val validMaxTiers = grouped.keys
            .map { it.second }
            .filter { it > 0 }
            .distinct()
            .sorted()

        return grouped.entries
            .map { (freqPair, indices) ->
                val (minMhz, maxMhz) = freqPair
                val role = classifyRole(maxMhz, validMaxTiers)
                CpuCluster(
                    coreIndices = indices.sorted(),
                    role = role,
                    minMhz = minMhz,
                    maxMhz = maxMhz
                )
            }
            .sortedWith(
                compareBy<CpuCluster>(
                    { if (it.maxMhz > 0) 0 else 1 },
                    { it.maxMhz },
                    { it.coreIndices.firstOrNull() ?: Int.MAX_VALUE }
                )
            )
    }

    /**
     * Parses the JSON payload produced by [NativeHardwareBridge.readCpuTopologyJson].
     */
    fun parseNativeCpuTopologyJson(jsonText: String): NativeCpuTopology? {
        val root = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
            ?: return null

        val rawCpuInfo = root.stringOrEmpty("rawCpuInfo")
        val configuredCount = root.intOrZero("cpuCountConfigured")
        val freqMap = linkedMapOf<Int, CpuFreqRange>()

        val coresArray = root["cores"] as? JsonArray
        coresArray?.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val index = obj.intOrNull("index") ?: return@forEach
            val minKhz = obj.longOrNull("minFreqKhz") ?: -1L
            val maxKhz = obj.longOrNull("maxFreqKhz") ?: -1L
            val siblings = obj.stringOrEmpty("coreSiblings")
            val related = obj.stringOrEmpty("relatedCpus")
            freqMap[index] = CpuFreqRange.fromKhz(
                minFreqKhz = minKhz,
                maxFreqKhz = maxKhz,
                coreSiblings = siblings,
                relatedCpus = related
            )
        }

        val info = parseCpuInfoText(rawCpuInfo)
        val clusters = buildClusters(rawCpuInfo, freqMap)
        val effectiveCount = maxOf(info.processorCount, freqMap.size, configuredCount)
        return NativeCpuTopology(
            info = info,
            clusters = clusters,
            configuredCpuCount = effectiveCount
        )
    }

    private fun classifyRole(maxMhz: Int, sortedValidMaxTiers: List<Int>): String {
        if (maxMhz <= 0 || sortedValidMaxTiers.isEmpty()) return "UNKNOWN"
        return when (sortedValidMaxTiers.size) {
            1 -> "UNKNOWN"
            2 -> if (maxMhz == sortedValidMaxTiers.first()) "LITTLE" else "BIG"
            else -> when (maxMhz) {
                sortedValidMaxTiers.first() -> "LITTLE"
                sortedValidMaxTiers.last() -> "PRIME"
                else -> "BIG"
            }
        }
    }

    private fun JsonObject.stringOrEmpty(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.intOrZero(key: String): Int =
        intOrNull(key) ?: 0

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
