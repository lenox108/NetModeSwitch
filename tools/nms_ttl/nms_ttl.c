// SPDX-License-Identifier: GPL-2.0
/*
 * nms_ttl: set the TTL (IPv4) and Hop Limit (IPv6) of tethered traffic leaving over cellular.
 *
 * For GKI kernels built without CONFIG_NETFILTER_XT_TARGET_HL, where xt_register_target() is
 * not exported either, so an xt_TTL module cannot load. A plain netfilter FORWARD hook needs
 * only exported symbols. It runs after ip_forward()/ip6_forward() decremented the TTL, so the
 * value set here is what the operator sees. Off until ttl / hl are set (0 = leave alone).
 */
#include <linux/module.h>
#include <linux/netfilter.h>
#include <linux/netfilter_ipv4.h>
#include <linux/netfilter_ipv6.h>
#include <linux/netdevice.h>
#include <linux/ip.h>
#include <linux/ipv6.h>
#include <linux/skbuff.h>
#include <linux/string.h>
#include <net/checksum.h>
#include <net/net_namespace.h>

static int ttl;
module_param(ttl, int, 0644);
MODULE_PARM_DESC(ttl, "IPv4 TTL for tethered packets to cellular, 1..255; 0 = off");

static int hl;
module_param(hl, int, 0644);
MODULE_PARM_DESC(hl, "IPv6 hop limit for tethered packets to cellular, 1..255; 0 = off");

static char in_prefixes[128] = "wlan,ap_br,swlan,softap,rndis,ncm,usb,bt-pan";
module_param_string(in_prefixes, in_prefixes, sizeof(in_prefixes), 0644);
MODULE_PARM_DESC(in_prefixes, "Comma-separated name prefixes of tethering interfaces");

static char out_prefixes[128] = "rmnet,v4-rmnet,ccmni,v4-ccmni,seth,wwan,qmimux";
module_param_string(out_prefixes, out_prefixes, sizeof(out_prefixes), 0644);
MODULE_PARM_DESC(out_prefixes, "Comma-separated name prefixes of cellular interfaces");

static unsigned long hits4;
module_param(hits4, ulong, 0444);
static unsigned long hits6;
module_param(hits6, ulong, 0444);

static bool matches(const struct net_device *dev, const char *list)
{
	const char *p = list;
	size_t n;

	if (!dev)
		return false;
	while (*p) {
		n = strcspn(p, ",");
		if (n && n < IFNAMSIZ && !strncmp(dev->name, p, n))
			return true;
		p += n;
		if (*p == ',')
			p++;
	}
	return false;
}

static bool tethered(const struct nf_hook_state *state)
{
	return matches(state->in, in_prefixes) && matches(state->out, out_prefixes);
}

static unsigned int ttl4(void *priv, struct sk_buff *skb, const struct nf_hook_state *state)
{
	int value = READ_ONCE(ttl);
	struct iphdr *iph;

	if (value <= 0 || value > 255 || !tethered(state))
		return NF_ACCEPT;
	if (skb_ensure_writable(skb, sizeof(struct iphdr)))
		return NF_ACCEPT;
	iph = ip_hdr(skb);
	if (iph->ttl != value) {
		csum_replace2(&iph->check, htons(iph->ttl << 8), htons(value << 8));
		iph->ttl = value;
	}
	hits4++;
	return NF_ACCEPT;
}

static unsigned int hl6(void *priv, struct sk_buff *skb, const struct nf_hook_state *state)
{
	int value = READ_ONCE(hl);

	if (value <= 0 || value > 255 || !tethered(state))
		return NF_ACCEPT;
	if (skb_ensure_writable(skb, sizeof(struct ipv6hdr)))
		return NF_ACCEPT;
	ipv6_hdr(skb)->hop_limit = value;
	hits6++;
	return NF_ACCEPT;
}

static const struct nf_hook_ops ops[] = {
	{ .hook = ttl4, .pf = NFPROTO_IPV4, .hooknum = NF_INET_FORWARD, .priority = NF_IP_PRI_MANGLE },
	{ .hook = hl6, .pf = NFPROTO_IPV6, .hooknum = NF_INET_FORWARD, .priority = NF_IP6_PRI_MANGLE },
};

static int __init nms_ttl_init(void)
{
	int err = nf_register_net_hooks(&init_net, ops, ARRAY_SIZE(ops));

	pr_info("nms_ttl: %s (ttl=%d hl=%d)\n", err ? "hook failed" : "loaded", ttl, hl);
	return err;
}

static void __exit nms_ttl_exit(void)
{
	nf_unregister_net_hooks(&init_net, ops, ARRAY_SIZE(ops));
	pr_info("nms_ttl: unloaded\n");
}

module_init(nms_ttl_init);
module_exit(nms_ttl_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("TTL / hop limit for tethered traffic (NetModeSwitch)");
