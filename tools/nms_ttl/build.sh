#!/bin/zsh
# Builds nms_ttl.ko for the phone's exact GKI kernel in a Lima Ubuntu VM ("kbuild").
# Needs: the phone on adb with root; brew install lima. See README.md.
set -e
REL=${REL:-6.12.69-android16-6-g5fd39602326e-ab16372235-4k}
BUILD=${BUILD:-16372235}
SHA=${SHA:-5fd39602326ec050bf53ae07528e1fe1ecefb531}
HERE=${0:A:h}
limactl list -q | grep -qx kbuild || limactl start --name=kbuild --cpus=6 --memory=8 --disk=40 --tty=false template:ubuntu-24.04
G=$(limactl shell kbuild -- bash -lc 'echo $HOME')
limactl shell kbuild -- bash -lc 'sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq clang-19 lld-19 llvm-19 make bc flex bison libelf-dev libssl-dev git python3 kmod libdw-dev dwarves libzstd-dev >/dev/null'
adb shell 'su -c "cat /proc/config.gz"' | gunzip > /tmp/nms_phone.config
curl -sL -o /tmp/nms_vmlinux.symvers "https://ci.android.com/builds/submitted/$BUILD/kernel_aarch64/latest/raw/vmlinux.symvers"
limactl shell kbuild -- mkdir -p $G/k/mod
limactl copy /tmp/nms_phone.config kbuild:$G/k/phone.config
limactl copy /tmp/nms_vmlinux.symvers kbuild:$G/k/vmlinux.symvers
limactl copy $HERE/nms_ttl.c $HERE/Makefile kbuild:$G/k/mod/
limactl shell kbuild -- bash -lc "set -e; cd ~/k; [ -d src/.git ] || git init -q src; cd src
  git remote get-url origin >/dev/null 2>&1 || git remote add origin https://android.googlesource.com/kernel/common
  git fetch -q --depth 1 origin $SHA; git checkout -q FETCH_HEAD
  cp ../phone.config .config; M='make -s ARCH=arm64 LLVM=-19 -j6'
  \$M olddefconfig; \$M KERNELRELEASE=$REL modules_prepare
  cp ../vmlinux.symvers Module.symvers; touch protected_module_names_list ../mod/protected_module_names_list
  \$M KERNELRELEASE=$REL M=\$HOME/k/mod modules"
limactl copy kbuild:$G/k/mod/nms_ttl.ko $HERE/ksu/nms_ttl.ko
echo $REL > $HERE/ksu/release
(cd $HERE/ksu && rm -f ../nms_ttl-ksu.zip && zip -q -r ../nms_ttl-ksu.zip module.prop service.sh nms_ttl.ko release)
echo "built $HERE/nms_ttl-ksu.zip"
