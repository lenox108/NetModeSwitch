# nms_ttl — модуль ядра для TTL при раздаче

Ядро телефона (GKI 6.12, OnePlus CPH2747) собрано без `CONFIG_NETFILTER_XT_TARGET_HL`, а
`xt_register_target` в нём не экспортирован — обычный модуль `xt_HL.ko` не загрузится.
`nms_ttl` вместо цели iptables ставит обычный netfilter-хук FORWARD (IPv4 и IPv6, приоритет
mangle) и меняет TTL / Hop Limit только у пакетов «интерфейс раздачи → мобильный интерфейс».
Нужны только экспортированные символы ядра (`nf_register_net_hooks`, `skb_ensure_writable`, …).

- Пока `ttl` и `hl` равны 0 (по умолчанию), модуль ничего не меняет.
- Параметры: `/sys/module/nms_ttl/parameters/{ttl,hl,in_prefixes,out_prefixes,hits4,hits6}`.
  NetModeSwitch пишет туда точные имена интерфейсов и значения (`NetworkScripts.moduleTtl`),
  когда iptables не умеет TTL, а модуль загружен.
- `ksu/` — модуль KernelSU: грузит `.ko` после `sys.boot_completed`; если ядро сменилось
  (OTA) — не грузит; если прошлая загрузка не завершилась — выключает себя (`disable`).
- Сборка: `./build.sh` (Lima VM `kbuild`, clang/lld 19, исходники `kernel/common` на коммите
  ядра, конфиг с телефона, `vmlinux.symvers` сборки Google). После OTA поменяй `REL`, `BUILD`,
  `SHA` по `/proc/version` и `uname -r` и пересобери.
