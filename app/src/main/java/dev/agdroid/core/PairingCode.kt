package dev.agdroid.core

import dev.agdroid.R
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

/**
 * Код сопряжения agterm (QR = текст URL), см. docs/protocol/03 §1.1:
 * `agterm://host?h=<addr>[&p=<port>]&u=<user>&fp=<SHA256:…>[,…][&k=<base64 seed>][&c=1]`.
 */
data class PairingCode(
    val host: String,
    val port: Int,
    val user: String,
    val fingerprints: List<String>,
    val inviteSeed: ByteArray,
    val confirm: Boolean,
) {
    sealed class Error(override val text: UiText) : Exception(text.toString()), HasUiText {
        class NotAgterm : Error(UiText.of(R.string.code_not_agterm))
        class Malformed(what: UiText) : Error(UiText.of(R.string.code_malformed, what))
        class OldAgterm : Error(UiText.of(R.string.code_old))
    }

    companion object {
        private val fingerprintRe = Regex("^SHA256:[A-Za-z0-9+/]{43}$")

        fun parse(text: String): PairingCode {
            val uri = try { URI(text.trim()) } catch (e: Exception) { throw Error.NotAgterm() }
            if (uri.scheme != "agterm" || uri.host != "host") throw Error.NotAgterm()
            val params = mutableMapOf<String, String>()
            for (part in (uri.rawQuery ?: "").split('&').filter { it.isNotEmpty() }) {
                val i = part.indexOf('=')
                if (i <= 0) throw Error.Malformed(UiText.of(R.string.code_part_param))
                val key = part.substring(0, i)
                // '+' в коде всегда закодирован как %2B; литеральный '+' не превращаем в пробел
                val value = URLDecoder.decode(part.substring(i + 1).replace("+", "%2B"), "UTF-8")
                if (params.put(key, value) != null) throw Error.Malformed(UiText.of(R.string.code_part_repeat, key))
            }
            val host = params["h"]?.takeIf { isDialable(it) } ?: throw Error.Malformed(UiText.of(R.string.code_part_host))
            val port = params["p"]?.let { it.toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: throw Error.Malformed(UiText.of(R.string.code_part_port)) } ?: 22
            val user = params["u"]?.takeIf { u -> u.isNotEmpty() && u.none { it.isWhitespace() || it.isISOControl() } }
                ?: throw Error.Malformed(UiText.of(R.string.code_part_user))
            val fps = params["fp"]?.split(',') ?: throw Error.Malformed(UiText.of(R.string.code_part_fp))
            if (fps.any { !fingerprintRe.matches(it) }) throw Error.Malformed(UiText.of(R.string.code_part_fp))
            val k = params["k"] ?: throw Error.OldAgterm()
            val seed = try { Base64.getDecoder().decode(k) } catch (e: IllegalArgumentException) { throw Error.Malformed(UiText.of(R.string.code_part_key)) }
            if (seed.size != 32) throw Error.Malformed(UiText.of(R.string.code_part_key))
            val confirm = when (params["c"]) { null -> false; "1" -> true; else -> throw Error.Malformed(UiText.of(R.string.code_part_confirm)) }
            return PairingCode(host, port, user, fps, seed, confirm)
        }

        /**
         * Проверяет, что [address] — один IPv4/IPv6-литерал или ASCII DNS-имя без DNS-запросов
         * (agtermCore `PairingCode.isDialable`, :57-66).
         */
        fun isDialable(address: String): Boolean {
            if (address.isEmpty()) return false
            if (isIpv4(address) || isIpv6(address)) return true
            if (':' in address || address.length > 253) return false
            // в отличие от PairingCode.swift (где inet_pton падает и строка уходит в DNS), чисто числовые
            // dotted-строки вроде 256.0.0.1, 01.2.3.4 и 1.2.3 отсекаем как битые IPv4-литералы
            if (address.all { it in '0'..'9' || it == '.' }) return false
            return address.split('.').all { label ->
                label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
                    label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            }
        }

        private fun isIpv4(s: String): Boolean {
            val parts = s.split('.')
            if (parts.size != 4) return false
            return parts.all { p ->
                p.length in 1..3 && p.all { it in '0'..'9' } && (p.length == 1 || p[0] != '0') && p.toInt() in 0..255
            }
        }

        private fun isIpv6(s: String): Boolean {
            if (':' !in s || s.length > 45) return false
            // не принимаем скобки, zone id (%eth0) и тройные двоеточия
            if (s.contains(":::")) return false
            val halves = s.split("::")
            if (halves.size > 2) return false
            val compressed = halves.size == 2
            val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
            val rightRaw = if (compressed && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
            // одиночное ':' в начале или конце без '::' недопустимо
            if (!compressed && (left.first().isEmpty() || left.last().isEmpty())) return false
            if (compressed && ((halves[0].isNotEmpty() && left.any { it.isEmpty() }) || (halves[1].isNotEmpty() && rightRaw.any { it.isEmpty() }))) return false

            fun validHex(g: String) = g.length in 1..4 && g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

            var groups = 0
            // встроенный IPv4 допустим только в последних 32 битах (никогда до '::')
            if (compressed) {
                for (part in left) {
                    if (!validHex(part)) return false
                    groups += 1
                }
                for (i in rightRaw.indices) {
                    val part = rightRaw[i]
                    if ('.' in part) {
                        if (i != rightRaw.lastIndex || !isIpv4(part)) return false
                        groups += 2
                    } else {
                        if (!validHex(part)) return false
                        groups += 1
                    }
                }
                return groups < 8
            } else {
                for (i in left.indices) {
                    val part = left[i]
                    if ('.' in part) {
                        if (i != left.lastIndex || !isIpv4(part)) return false
                        groups += 2
                    } else {
                        if (!validHex(part)) return false
                        groups += 1
                    }
                }
                return groups == 8
            }
        }
    }

    override fun equals(other: Any?) = other is PairingCode && host == other.host && port == other.port &&
        user == other.user && fingerprints == other.fingerprints && inviteSeed.contentEquals(other.inviteSeed) && confirm == other.confirm

    override fun hashCode() = listOf(host, port, user, fingerprints, inviteSeed.contentHashCode(), confirm).hashCode()
}
