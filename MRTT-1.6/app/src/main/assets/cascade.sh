#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail

if [[ ($# != 5 && $# != 6) || ! $2 =~ ^[a-zA-Z0-9_-]{1,15}$ || ! $3 =~ ^[a-zA-Z0-9_-]{1,15}$ ||
      $2 = "$3" || ! $4 =~ ^[1-9][0-9]{0,8}$ || ! $5 =~ ^[1-9][0-9]{0,4}$ ]] ||
   (( $4 <= 255 || $5 >= 32765 )); then
    echo "Usage: $0 {guard|up|down|remove} MRTT_TUN EXIT_TUN ROUTE_TABLE RULE_PRIORITY [EXIT_ADDRESS]" >&2
    exit 2
fi

action=$1 ingress=$2 egress=$3 table=$4 priority=$5 address=${6:-}
chain=MRTTCASCADE

# Fail closed if the exit vanishes. The rule and its blackhole survive
# the exit client stopping; only remove restores normal forwarding.
case "$action" in
    guard|up)
        existing=$(ip -4 rule show pref "$priority")
        expected="${priority}: iif $ingress lookup $table"
        # If the ingress is absent, iproute2 displays the rule as detached.
        existing=${existing// \[detached\]/}
        if [[ -n $existing && $(xargs <<< "$existing") != "$expected" &&
              $(xargs <<< "$existing") != "${priority}: from all iif $ingress lookup $table" ]]; then
            echo "Routing priority $priority is already in use" >&2
            exit 1
        fi
        ip -4 route replace blackhole default metric 32767 table "$table"
        if [[ -z $existing ]]; then
            ip -4 rule add pref "$priority" iif "$ingress" table "$table"
        fi
        if [[ $action == guard ]]; then
            exit 0
        fi
        # The exit accepts only the IPv4 address it assigned. The client keeps it off the
        # interface (it may equal a client of this server), so traffic is SNATed to it.
        [[ $address =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || {
            echo "The cascade exit address is missing" >&2
            exit 1
        }
        iptables -t nat -D POSTROUTING -o "$egress" -m comment --comment MRTT_CASCADE -j MASQUERADE 2>/dev/null || true
        iptables -t nat -N "$chain" 2>/dev/null || true
        iptables -t nat -C POSTROUTING -o "$egress" -m comment --comment MRTT_CASCADE -j "$chain" 2>/dev/null ||
            iptables -t nat -A POSTROUTING -o "$egress" -m comment --comment MRTT_CASCADE -j "$chain"
        iptables -t nat -F "$chain"
        iptables -t nat -A "$chain" -j SNAT --to-source "$address"
        sysctl -qw "net.ipv4.conf.$egress.rp_filter=2"
        ip -4 route replace default dev "$egress" metric 10 table "$table"
        ;;
    down)
        ip -4 route del default dev "$egress" metric 10 table "$table" 2>/dev/null || true
        ;;
    remove)
        iptables -t nat -D POSTROUTING -o "$egress" -m comment --comment MRTT_CASCADE -j MASQUERADE 2>/dev/null || true
        iptables -t nat -D POSTROUTING -o "$egress" -m comment --comment MRTT_CASCADE -j "$chain" 2>/dev/null || true
        iptables -t nat -F "$chain" 2>/dev/null || true
        iptables -t nat -X "$chain" 2>/dev/null || true
        ip -4 rule del pref "$priority" iif "$ingress" table "$table" 2>/dev/null || true
        ip -4 route del default dev "$egress" metric 10 table "$table" 2>/dev/null || true
        ip -4 route del blackhole default metric 32767 table "$table" 2>/dev/null || true
        ;;
    *)
        echo "Unknown action: $action" >&2
        exit 2
        ;;
esac
