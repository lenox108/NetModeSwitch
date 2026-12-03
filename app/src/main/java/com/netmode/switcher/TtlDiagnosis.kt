package com.netmode.switcher

/**
 * Why TTL can or cannot be fixed on this phone, read-only: kernel version and config, the
 * targets the kernel has registered, a module file on disk, and whether iptables knows TTL.
 */
internal data class TtlReport(val text: String, val ok: Boolean, val loadable: String?)

internal object TtlDiagnosis {
    private val modulePath = Regex("^/[A-Za-z0-9_./-]+\\.ko$")

    /** Read-only. Prints one tagged line per fact. */
    val SCRIPT = """
echo "@UNAME $(uname -r)"
echo "@IPT $(iptables --version 2>&1 | head -1)"
echo "@T4 $(grep -c '^TTL$' /proc/net/ip_tables_targets 2>/dev/null)"
echo "@T6 $(grep -c '^HL$' /proc/net/ip6_tables_targets 2>/dev/null)"
if [ -r /proc/config.gz ]; then
  zcat /proc/config.gz 2>/dev/null | grep -E '^(# )?CONFIG_(NETFILTER_XT_TARGET_HL|IP_NF_TARGET_TTL|IP6_NF_TARGET_HL|MODULE_SIG_FORCE)[= ]' | sed 's/^/@CFG /'
else
  echo "@NOCFG"
fi
for f in $(find /vendor/lib/modules /vendor_dlkm/lib/modules /system/lib/modules /system_dlkm/lib/modules /lib/modules /data/adb/modules -maxdepth 5 \( -name 'xt_HL.ko' -o -name 'xt_hl.ko' -o -name 'ipt_TTL.ko' -o -name 'ip6t_HL.ko' -o -name 'nms_ttl.ko' \) 2>/dev/null | head -5); do echo "@MOD ${'$'}f"; done
echo "@LOADED $(grep -ciE '^(xt_hl|ipt_ttl|ip6t_hl) ' /proc/modules 2>/dev/null)"
echo "@USER $(iptables -j TTL -h 2>&1 | grep -ci 'TTL target options')"
if [ -d /sys/module/nms_ttl/parameters ]; then
  P=/sys/module/nms_ttl/parameters
  echo "@NMS $(cat ${'$'}P/ttl) $(cat ${'$'}P/hl) $(cat ${'$'}P/hits4) $(cat ${'$'}P/hits6)"
fi
"""

    fun parse(out: String, probeOk: Boolean?): TtlReport {
        val lines = out.lineSequence().map { it.trim() }.toList()
        fun tag(name: String) = lines.firstOrNull { it.startsWith("@$name ") || it == "@$name" }?.removePrefix("@$name")?.trim()
        val kernel = tag("UNAME").orEmpty()
        val t4 = (tag("T4")?.toIntOrNull() ?: 0) > 0
        val t6 = (tag("T6")?.toIntOrNull() ?: 0) > 0
        val cfg = lines.filter { it.startsWith("@CFG ") }.map { it.removePrefix("@CFG ") }
        fun config(key: String): String? = cfg.firstOrNull { it.startsWith("CONFIG_$key=") }?.substringAfter('=')
            ?: if (cfg.any { it == "# CONFIG_$key is not set" }) "n" else null
        val hl = config("NETFILTER_XT_TARGET_HL") ?: config("IP_NF_TARGET_TTL")
        val modules = lines.filter { it.startsWith("@MOD ") }.map { it.removePrefix("@MOD ").trim() }.filter(modulePath::matches)
        val loaded = (tag("LOADED")?.toIntOrNull() ?: 0) > 0
        val user = (tag("USER")?.toIntOrNull() ?: 0) > 0
        // "ttl hl hits4 hits6" of our own module, when it is loaded.
        val nms = tag("NMS")?.split(' ')?.mapNotNull { it.toLongOrNull() }?.takeIf { it.size == 4 }
        val ok = probeOk == true || t4 || nms != null
        val loadable = if (!ok && !loaded) modules.firstOrNull() else null

        val facts = buildList {
            add("Ядро: ${kernel.ifBlank { "неизвестно" }}")
            add("Цель TTL в ядре (IPv4): " + if (t4) "есть" else "нет")
            add("Цель HL в ядре (IPv6): " + if (t6) "есть" else "нет")
            add("Конфиг ядра: " + when (hl) {
                "y" -> "TTL/HL встроены"
                "m" -> "TTL/HL собраны модулем"
                "n" -> "TTL/HL не собраны"
                else -> if (tag("NOCFG") != null) "недоступен (/proc/config.gz нет)" else "нет сведений"
            })
            add("Файл модуля: " + (modules.firstOrNull() ?: "не найден") + if (loaded) " (загружен)" else "")
            add("iptables знает TTL: " + if (user) "да" else "нет")
            if (config("MODULE_SIG_FORCE") == "y") add("Ядро принимает только подписанные модули")
            nms?.let { (ttl, hl, h4, h6) ->
                add("Модуль nms_ttl: загружен · TTL ${if (ttl == 0L) "выкл" else ttl} · Hop Limit ${if (hl == 0L) "выкл" else hl}")
                add("Пакетов исправлено: IPv4 $h4 · IPv6 $h6")
            }
        }
        val verdict = when {
            nms != null && probeOk != true -> "Итог: TTL меняет модуль nms_ttl. Включи «Фиксировать TTL» и маршрут «Напрямую»; " +
                "счётчик пакетов растёт, когда устройства на раздаче выходят в интернет."
            ok && probeOk != false -> "Итог: ядро умеет менять TTL — фиксация должна работать."
            loadable != null -> "Итог: модуль есть на телефоне, но не загружен. Нажми «Загрузить модуль» — после перезагрузки телефона загрузка нужна снова."
            t4 && probeOk == false && !user -> "Итог: ядро умеет, но iptables этой прошивки не знает TTL. Приложение это обойти не может."
            else -> "Итог: ядро телефона не умеет менять TTL, и приложение это не исправит. Варианты:\n" +
                "• Раздавать через VPN или Proxy — трафик выходит от телефона, TTL не выдаёт раздачу.\n" +
                "• Поставить TTL 65 на подключаемом устройстве (телефон уменьшит до 64):\n" +
                "   macOS: sudo sysctl -w net.inet.ip.ttl=65 и net.inet6.ip6.hlim=65\n" +
                "   Windows: реестр Tcpip\\Parameters, DefaultTTL = 65, перезагрузка\n" +
                "   Linux: sudo sysctl -w net.ipv4.ip_default_ttl=65\n" +
                "• Ядро с CONFIG_NETFILTER_XT_TARGET_HL (кастомное ядро или модуль KernelSU под ваше ядро $kernel)."
        }
        return TtlReport((facts + "" + verdict).joinToString("\n"), ok, loadable)
    }

    fun loadScript(path: String): String {
        require(modulePath.matches(path))
        return "insmod ${NetworkScripts.quote(path)} 2>&1; echo \"@RC $?\""
    }
}
