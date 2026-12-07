/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.rtbishop.look4sat.core.domain.utility

import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.predict.OrbitalData
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.InputStream
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.math.pow

class DataParser(private val dispatcher: CoroutineDispatcher) {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    suspend fun parseCSVStream(stream: InputStream): List<OrbitalData> = withContext(dispatcher) {
        stream.bufferedReader().useLines { lines ->
            lines.drop(1).mapNotNull { parseCSV(it.split(",")) }.toList()
        }
    }

    suspend fun parseTLEStream(stream: InputStream): List<OrbitalData> = withContext(dispatcher) {
        stream.bufferedReader().readLines()
            .chunked(3)
            .filter { it.size == 3 && it[1].startsWith("1") && it[2].startsWith("2") }
            .mapNotNull { parseTLE(it) }
    }

    /** Flat CCSDS OMM JSON (SatNOGS orbital API, CelesTrak GP JSON). */
    suspend fun parseOmmJsonStream(stream: InputStream): List<OrbitalData> = withContext(dispatcher) {
        val root = runCatching {
            json.parseToJsonElement(stream.bufferedReader().readText().removePrefix("\uFEFF"))
        }.getOrNull()
        when (root) {
            is JsonArray -> root.mapNotNull { (it as? JsonObject)?.let(::parseOmm) }
            is JsonObject -> listOfNotNull(parseOmm(root))
            else -> emptyList()
        }
    }

    private fun parseOmm(row: JsonObject): OrbitalData? = runCatching {
        fun field(key: String): String =
            (row[key] as? JsonPrimitive)?.content ?: error("Missing OMM field: $key")
        fun number(key: String): Double = field(key).toDouble().also { require(it.isFinite()) }
        val timestamp = field("EPOCH")
        // OMM timestamps without an explicit offset are UTC; accept Z and ISO offsets too.
        val utc = runCatching {
            OffsetDateTime.parse(timestamp).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime()
        }.getOrElse { LocalDateTime.parse(timestamp) }
        require(utc.year in 1957..2056) // YYDDD epoch convention of the existing propagator.
        val epoch = (utc.year % 100) * 1000 + utc.dayOfYear +
            utc.toLocalTime().toNanoOfDay() / 86_400_000_000_000.0
        val catnum = field("NORAD_CAT_ID").toInt().also { require(it > 0) }
        OrbitalData(
            name = field("OBJECT_NAME").trim().removePrefix("0 ").also {
                require(it.isNotBlank() && it != "null")
            },
            epoch = epoch,
            meanmo = number("MEAN_MOTION").also { require(it > 0) },
            eccn = number("ECCENTRICITY").also { require(it >= 0 && it < 1) },
            incl = number("INCLINATION").also { require(it in 0.0..180.0) },
            raan = number("RA_OF_ASC_NODE"),
            argper = number("ARG_OF_PERICENTER"),
            meanan = number("MEAN_ANOMALY"),
            catnum = catnum,
            bstar = number("BSTAR"),
            ndot = number("MEAN_MOTION_DOT")
        )
    }.onFailure { println("OMM JSON parsing exception: $it") }.getOrNull()

    suspend fun parseJSONStream(stream: InputStream, activeOnly: Boolean = false): List<SatRadio> = withContext(dispatcher) {
        runCatching {
            val root = json.parseToJsonElement(stream.bufferedReader().readText())
            (root as? JsonArray)?.mapNotNull { element ->
                // Raw SatNOGS mirrors include inactive records; match the direct active-only feed.
                if (activeOnly && ((element as? JsonObject)?.get("status") as? JsonPrimitive)?.content != "active") {
                    return@mapNotNull null
                }
                runCatching { json.decodeFromJsonElement<SatRadio>(element) }
                    .onFailure { println("JSON parsing exception: $it") }
                    .getOrNull()
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun parseCSV(values: List<String>): OrbitalData? = runCatching {
        val name = values[0]
        val timestamp = values[2]
        val year = timestamp.substring(0, 4)
        val month = timestamp.substring(5, 7).toInt()
        val dayOfMonth = timestamp.substring(8, 10).toInt()
        val dayInt = getDayOfYear(year.toInt(), month, dayOfMonth)
        val day = dayInt.toString().padStart(3, '0')
        val hour = timestamp.substring(11, 13).toInt() * 3600000
        val min = timestamp.substring(14, 16).toInt() * 60000
        val sec = timestamp.substring(17, 19).toInt() * 1000
        val ms = timestamp.substring(20, 26).toInt() / 1000.0
        val frac = ((hour + min + sec + ms) / 86400000.0).toString().substring(1)
        val epoch = "${year.substring(2)}$day$frac".toDouble()
        OrbitalData(
            name = name,
            epoch = epoch,
            meanmo = values[3].toDouble(),
            eccn = values[4].toDouble(),
            incl = values[5].toDouble(),
            raan = values[6].toDouble(),
            argper = values[7].toDouble(),
            meanan = values[8].toDouble(),
            catnum = values[11].toInt(),
            bstar = values[14].toDouble(),
            ndot = values[15].toDouble()
        )
    }.onFailure { println("CSV parsing exception: $it") }.getOrNull()

    private fun parseTLE(tle: List<String>): OrbitalData? = runCatching {
        val line1 = tle[1]
        val line2 = tle[2]
        val catnum = parseTleCatalogNumber(line1.substring(2, 7))
        require(catnum == parseTleCatalogNumber(line2.substring(2, 7))) {
            "TLE catalog numbers do not match"
        }
        OrbitalData(
            name = tle[0].trim().removePrefix("0 "),
            epoch = line1.substring(18, 32).toDouble(),
            meanmo = line2.substring(52, 63).toDouble(),
            eccn = line2.substring(26, 33).toDouble() / 1e7,
            incl = line2.substring(8, 16).toDouble(),
            raan = line2.substring(17, 25).toDouble(),
            argper = line2.substring(34, 42).toDouble(),
            meanan = line2.substring(43, 51).toDouble(),
            catnum = catnum,
            bstar = 1e-5 * line1.substring(53, 59).toDouble() / 10.0.pow(line1.substring(60, 61).toDouble()),
            ndot = line1.substring(33, 43).trim().toDouble()
        )
    }.onFailure { println("TLE parsing exception: $it") }.getOrNull()

    /** Decode the five-column TLE catalog field, including Space-Track Alpha-5.
     * A=10, B=11, ..., Z=33; I and O are excluded. The suffix is four decimal digits.
     * Internally all catalogs (including numeric OMM/CSV) use the same Int identifier.
     */
    private fun parseTleCatalogNumber(field: String): Int {
        val value = field.trim()
        require(value.isNotEmpty()) { "Empty TLE catalog number" }
        if (value.all { it in '0'..'9' }) return value.toInt()

        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ"
        require(value.length == 5 && value.substring(1).all { it in '0'..'9' }) {
            "Invalid Alpha-5 catalog number: $value"
        }
        val prefix = alphabet.indexOf(value[0])
        require(prefix >= 0) { "Invalid Alpha-5 prefix: $value" }
        return (prefix + 10) * 10_000 + value.substring(1).toInt()
    }

    fun isLeapYear(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

    fun getDayOfYear(year: Int, month: Int, dayOfMonth: Int): Int {
        val daysInMonth = intArrayOf(31, if (isLeapYear(year)) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        return daysInMonth.take(month - 1).sum() + dayOfMonth
    }
}
