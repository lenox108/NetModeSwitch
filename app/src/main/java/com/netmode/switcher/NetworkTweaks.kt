package com.netmode.switcher

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * TTL for direct cellular tethering, IPv4 and IPv6 alike: an operator that tells tethering by a
 * client's TTL can tell it by its IPv6 hop limit just as well, so fixing only the TTL gave the
 * game away over IPv6. Where the kernel cannot set the hop limit, the tethered clients' IPv6 is
 * blocked instead, so they fall back to IPv4 with its fixed TTL. Nothing else of IPv6 is touched:
 * not the phone's own, not AdGuard's, not a VPN's.
 */
object NetworkTweaks {
    private val lock = Mutex()
    @Volatile var status: String = ""
        private set

    /** The old separate IPv6 switch only leaves rules behind to remove, kept on record in [Prefs.networkTweaksState]. */
    fun needed(): Boolean = Prefs.tetherTtlEnabled || Prefs.networkTweaksState != null

    /** libsu drops stderr by default: without the redirect every iptables error read as "nothing". */
    private suspend fun run(script: String): String = Root.exec("{\n$script\n} 2>&1", 30_000)

    private suspend fun checked(script: String, marker: String): String {
        val out = run(script)
        check(out.lineSequence().any { it.trim() == marker }) {
            out.lineSequence().filterNot { it.startsWith("@") }.joinToString(" ").take(240)
                .ifBlank { "команда не выполнилась" }
        }
        return out
    }

    private const val NO_KERNEL = "ядро телефона не умеет менять TTL (нет модуля xt_TTL / xt_HL). " +
        "Раздавай через VPN или Proxy — там TTL не выдаёт раздачу"

    /** What iptables prints when the TTL/HL target is missing from the kernel or from iptables. */
    internal fun unsupported(text: String): Boolean =
        listOf("Couldn't load target", "No chain/target/match", "not supported", "Unknown target", "unknown option")
            .any { text.contains(it, ignoreCase = true) }

    private fun ttlFailure(e: Exception): String =
        if (unsupported(e.message.orEmpty())) NO_KERNEL else e.message.orEmpty()

    /**
     * Kernel support for the TTL target, probed once per boot: the kernel cannot gain the module
     * while running, and retrying a missing one every minute only produced a stream of errors.
     */
    private data class Support(val boot: String, val ttl: Boolean)
    @Volatile private var support: Support? = null

    private suspend fun moduleLoaded(): Boolean =
        Root.exec("[ -w ${NetworkScripts.NMS_PARAMS}/ttl ] && echo @NMS_MOD").contains("@NMS_MOD")

    /** Forget the probe, so the next [apply] asks the kernel again ("Проверить TTL"). */
    fun recheck() { support = null }

    /** Null when the probe could not tell (iptables busy, shell died): asked again next time. */
    private suspend fun ttlSupported(): Boolean? {
        val boot = Root.exec("cat /proc/sys/kernel/random/boot_id").trim()
        support?.takeIf { it.boot == boot }?.let { return it.ttl }
        val out = run(NetworkScripts.probeTtl())
        val result = when {
            out.lineSequence().any { it.trim() == "@TTL_SUPPORTED" } -> true
            unsupported(out) -> false
            else -> null
        }
        if (result != null && boot.isNotEmpty()) support = Support(boot, result)
        return result
    }

    suspend fun apply(): String = lock.withLock {
        // Avoid a root probe on every network event for users who never enabled either switch.
        if (!needed()) return@withLock "".also { status = it }
        if (Privileged.choose() != Backend.ROOT) return@withLock "TTL / IPv6: нужен root".also { status = it }
        val saved = JSONObject(Prefs.networkTweaksState ?: "{}")
        fun save() { Prefs.networkTweaksState = if (saved.length() == 0) null else saved.toString() }
        val lines = mutableListOf<String>()
        suspend fun attempt(name: String, action: suspend () -> Unit) {
            try { action() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                lines += "$name: ошибка — ${e.message}"
            }
        }

        // Offload may skip netfilter entirely, including the tethered clients' IPv6 firewall.
        val wanted = Prefs.tetherTtlEnabled && Prefs.tetherMode == TetherMode.DIRECT
        // Without the kernel module there is nothing to fix: keep offload (speed) and no rules.
        val kernel = if (wanted) runCatching { ttlSupported() }.getOrNull() else null
        // Our own kernel module (tools/nms_ttl) stands in where iptables has no TTL target.
        val module = wanted && kernel == false && runCatching { moduleLoaded() }.getOrDefault(false)
        val ttl = wanted && kernel != false
        if (wanted && kernel == false && !module) lines += "TTL: $NO_KERNEL"
        var offloadReady = false
        attempt("Ускорение раздачи") {
            if (ttl || module) {
                if (!saved.has("offload")) {
                    val out = Root.exec("echo @HW \$(settings get global tether_offload_disabled)\necho @BPF \$(device_config get connectivity override_tether_enable_bpf_offload)")
                    fun value(tag: String) = out.lineSequence().firstOrNull { it.startsWith("$tag ") }
                        ?.substringAfter(' ')?.trim()?.takeIf { it.isNotEmpty() }
                        ?: error("не удалось сохранить настройки ускорения")
                    saved.put("offload", JSONObject().put("hardware", value("@HW")).put("bpf", value("@BPF")))
                    save() // Persist before the first mutation, including across process death.
                }
                checked(NetworkScripts.disableOffload(), "@OFFLOAD_OFF")
                offloadReady = true
            } else saved.optJSONObject("offload")?.let { old ->
                checked(NetworkScripts.restoreOffload(old.getString("hardware"), old.getString("bpf")), "@OFFLOAD_RESTORED")
                saved.remove("offload")
                save()
            }
        }

        // Restore the phone even if installing the client guard failed. A failed tethering
        // command must not leave AdGuard or the phone's VPN with the old global IPv6 ban.
        // When the guard succeeded it stays in place throughout this migration.
        attempt("IPv6 телефона") {
            saved.optJSONObject("ipv6")?.let { old ->
                val boot = Root.exec("cat /proc/sys/kernel/random/boot_id").trim()
                check(boot.isNotEmpty()) { "не удалось проверить загрузку" }
                // sysctls reset at boot; never restore values from an earlier boot to new interfaces.
                val values = if (boot == old.getString("boot")) old.getJSONObject("values").let { v ->
                    v.keys().asSequence().associateWith { v.getInt(it) }
                } else null
                checked(NetworkScripts.restoreLegacyIpv6(values), "@IPV6_RESTORED")
                saved.remove("ipv6")
                save()
                lines += "IPv6 телефона: прежние настройки восстановлены"
            }
        }

        // What the IPv6 step needs from the TTL one: where the rules went, and with what value.
        var placed: Triple<String, List<String>, Int>? = null
        attempt("TTL") {
            if (!module) checked(NetworkScripts.moduleOff(), "@NMS_MOD_OFF")
            if (module) {
                checked(NetworkScripts.clearTtl(), "@TTL_CLEARED")
                saved.remove("ttl")
                save()
                val ap = TetherRoute.apInterface()
                val upstreams = cellularInterfaces()
                if (ap == null || upstreams.isEmpty()) {
                    checked(NetworkScripts.moduleOff(), "@NMS_MOD_OFF")
                    lines += if (ap == null) "TTL: включится вместе с точкой доступа (модуль nms_ttl)" else "TTL: ожидание мобильной сети"
                } else {
                    val v4 = Prefs.tetherTtlValue.takeIf { it != 0 } ?: Root.exec("cat /proc/sys/net/ipv4/ip_default_ttl")
                        .trim().toIntOrNull()?.takeIf { it in 1..255 } ?: error("не удалось определить TTL телефона")
                    val v6 = Prefs.tetherTtlValue.takeIf { it != 0 } ?: Root.exec("cat /proc/sys/net/ipv6/conf/default/hop_limit")
                        .trim().toIntOrNull()?.takeIf { it in 1..255 } ?: v4
                    val downstreams = TetherRoute.tetherInterfaces().ifEmpty { listOf(ap) }
                    checked(NetworkScripts.moduleTtl(downstreams, upstreams, v4, v6), "@NMS_MOD_OK")
                    lines += "TTL: $v4 · IPv6 Hop Limit $v6 · модуль ядра nms_ttl"
                    if (!offloadReady) lines += "TTL: ускорение раздачи не отключилось — часть трафика может пройти без TTL. Перезапусти точку доступа"
                }
            } else if (!ttl) {
                checked(NetworkScripts.clearTtl(), "@TTL_CLEARED")
                saved.remove("ttl")
                save()
                if (Prefs.tetherTtlEnabled && Prefs.tetherMode != TetherMode.DIRECT) lines += "TTL: пауза — выбран VPN / Proxy"
            } else {
                val ap = TetherRoute.apInterface()
                val upstreams = cellularInterfaces()
                if (ap == null || upstreams.isEmpty()) {
                    checked(NetworkScripts.clearTtl(), "@TTL_CLEARED")
                    saved.remove("ttl")
                    save()
                    lines += if (ap == null) "TTL: включится вместе с точкой доступа" else "TTL: ожидание мобильной сети"
                } else {
                    val value = Prefs.tetherTtlValue.takeIf { it != 0 } ?: Root.exec("cat /proc/sys/net/ipv4/ip_default_ttl")
                        .trim().toIntOrNull()?.takeIf { it in 1..255 } ?: error("не удалось определить TTL телефона")
                    saved.put("ttl", true)
                    save()
                    try {
                        checked(NetworkScripts.ttl(ap, upstreams, value), "@TTL_OK")
                    } catch (e: Exception) {
                        Root.exec(NetworkScripts.clearTtl())
                        saved.remove("ttl")
                        save()
                        if (unsupported(e.message.orEmpty())) support = Support(Root.exec("cat /proc/sys/kernel/random/boot_id").trim(), false)
                        throw IllegalStateException(ttlFailure(e), e)
                    }
                    lines += "TTL: $value · правила установлены"
                    // Rules without offload off still catch what passes netfilter: better than none.
                    if (!offloadReady) lines += "TTL: ускорение раздачи не отключилось — часть трафика может пройти без TTL. Перезапусти точку доступа"
                    placed = Triple(ap, upstreams, value)
                }
            }
        }

        attempt("IPv6") {
            val (ap, upstreams, ttlValue) = placed ?: run {
                checked(NetworkScripts.clearHl(), "@HL_CLEARED")
                checked(NetworkScripts.clearTetherIpv6(), "@TETHER6_CLEARED")
                saved.remove("hl"); saved.remove("tetherIpv6")
                save()
                return@attempt
            }
            // The phone's own hop limit for "Автоматически", as the TTL takes the phone's TTL.
            val value = if (Prefs.tetherTtlValue != 0) ttlValue
            else Root.exec("cat /proc/sys/net/ipv6/conf/default/hop_limit").trim().toIntOrNull()?.takeIf { it in 1..255 } ?: ttlValue
            saved.put("hl", true)
            save()
            val hl = runCatching { checked(NetworkScripts.hl(ap, upstreams, value), "@HL_OK") }
            if (hl.isSuccess) {
                checked(NetworkScripts.clearTetherIpv6(), "@TETHER6_CLEARED")
                saved.remove("tetherIpv6")
                save()
                lines += "IPv6: Hop Limit $value · IPv6 у устройств работает"
            } else {
                Root.exec(NetworkScripts.clearHl())
                saved.remove("hl")
                val interfaces = TetherRoute.tetherInterfaces()
                saved.put("tetherIpv6", true)
                save()
                checked(NetworkScripts.tetherIpv6(interfaces.ifEmpty { listOf(ap) }), "@TETHER6_BLOCKED")
                lines += "IPv6: ядро не умеет менять Hop Limit — IPv6 у устройств на раздаче заблокирован, иначе по нему видна раздача"
            }
        }
        val next = lines.joinToString("\n")
        // Every network event and the minute check land here: log a change, not a repeat.
        if (next != status && next.isNotBlank()) Prefs.log("TTL / IPv6: " + next.replace("\n", "; "))
        status = next
        status
    }

    /** Explicit egress interfaces keep Wi-Fi sharing, LAN traffic and the phone itself intact. */
    @Suppress("DEPRECATION")
    private fun cellularInterfaces(): List<String> {
        val cm = App.ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.flatMap { network ->
            val caps = cm.getNetworkCapabilities(network)
            val name = cm.getLinkProperties(network)?.interfaceName
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && name != null) {
                // 464XLAT may expose a stacked IPv4 interface on IPv6 cellular networks.
                listOf(name, "v4-$name")
            } else emptyList()
        }.filter(NetworkScripts::validInterface).distinct()
    }

    /** Counters prove packets reached the rule; installation alone is not an operator test. */
    suspend fun inspect(): String = lock.withLock {
        if (Privileged.choose() != Backend.ROOT) return@withLock "Нужен root"
        buildList {
            if (status.isNotBlank()) add(status)
            if (Prefs.tetherTtlEnabled && Prefs.tetherMode == TetherMode.DIRECT) {
                when (runCatching { ttlSupported() }.getOrNull()) {
                    true -> add("Проверка TTL: ядро поддерживает изменение")
                    false -> { add("Проверка TTL: $NO_KERNEL"); return@buildList }
                    null -> add("Проверка TTL: не удалось проверить, попробуй ещё раз")
                }
                val out = run("iptables -w 5 -t mangle -L NMS_TTL -nvx 2>/dev/null")
                val packets = Regex("(?m)^\\s*(\\d+)\\s+\\d+\\s+TTL\\b").findAll(out)
                    .sumOf { it.groupValues[1].toLongOrNull() ?: 0 }
                add(if (packets > 0) "Через правило TTL прошло пакетов: $packets"
                    else "Пакетов через правило TTL пока нет. Создай трафик на подключённом устройстве; если счётчик не растёт, перезапусти раздачу.")
            }
            if (Prefs.tetherTtlEnabled && Prefs.tetherMode == TetherMode.DIRECT) {
                val hl = runCatching { checked(NetworkScripts.probeHl(), "@HL_SUPPORTED") }.isSuccess
                if (hl) {
                    val out = Root.exec("ip6tables -w 5 -t mangle -L NMS_HL -nvx 2>/dev/null")
                    val packets = Regex("(?m)^\\s*(\\d+)\\s+\\d+\\s+HL\\b").findAll(out)
                        .sumOf { it.groupValues[1].toLongOrNull() ?: 0 }
                    add("Проверка IPv6: ядро меняет Hop Limit, IPv6 у устройств работает. Пакетов через правило: $packets")
                } else {
                    val interfaces = TetherRoute.tetherInterfaces()
                    val blocked = interfaces.isNotEmpty() &&
                        Root.exec(NetworkScripts.inspectTetherIpv6(interfaces)).lineSequence().any { it.trim() == "@TETHER6_OK" }
                    add(if (blocked) "Проверка IPv6: ядро не меняет Hop Limit — IPv6 у устройств на раздаче заблокирован. IPv6 телефона не отключается."
                        else "Проверка IPv6: ядро не меняет Hop Limit; блокировка включится вместе с раздачей.")
                }
            }
        }.joinToString("\n\n").ifBlank { "Фиксация TTL выключена" }
    }

    /** Full read-only report for "Проверить TTL", whatever the switch and route. */
    internal suspend fun diagnose(): TtlReport = lock.withLock {
        if (Privileged.choose() != Backend.ROOT) return@withLock TtlReport("Нужен root", false, null)
        support = null
        val probe = runCatching { ttlSupported() }.getOrNull()
        TtlDiagnosis.parse(run(TtlDiagnosis.SCRIPT), probe)
    }

    /** Explicit user action: load a module file found by [diagnose]. Returns a line for the screen. */
    suspend fun loadModule(path: String): String = lock.withLock {
        val out = run(TtlDiagnosis.loadScript(path))
        support = null
        val rc = out.lineSequence().firstOrNull { it.startsWith("@RC ") }?.removePrefix("@RC ")?.trim()
        if (rc == "0") "Модуль загружен" else "Модуль не загрузился: " +
            out.lineSequence().filterNot { it.startsWith("@") }.joinToString(" ").take(200).ifBlank { "код $rc" }
    }
}
