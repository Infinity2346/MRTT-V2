package main

import "log"

// ==================== Оптимизация ====================

func enableBBR() {
	log.Println("[SYS] Применяю настройки TCP сетевого пространства")
	cmds := [][]string{
		{"sysctl", "-w", "net.core.default_qdisc=fq"},
		{"sysctl", "-w", "net.ipv4.tcp_congestion_control=bbr"},
		{"sysctl", "-w", "net.core.rmem_max=33554432"},
		{"sysctl", "-w", "net.core.wmem_max=33554432"},
		{"sysctl", "-w", "net.core.rmem_default=4194304"},
		{"sysctl", "-w", "net.core.wmem_default=4194304"},
		{"sysctl", "-w", "net.core.netdev_max_backlog=65536"},
		{"sysctl", "-w", "net.core.somaxconn=16384"},
		{"sysctl", "-w", "net.ipv4.udp_rmem_min=16384"},
		{"sysctl", "-w", "net.ipv4.udp_wmem_min=16384"},
		{"sysctl", "-w", "net.ipv4.tcp_rmem=4096 87380 25165824"},
		{"sysctl", "-w", "net.ipv4.tcp_wmem=4096 65536 25165824"},
		{"sysctl", "-w", "net.ipv4.tcp_slow_start_after_idle=0"},
		{"sysctl", "-w", "net.ipv4.tcp_mtu_probing=1"},
	}
	for _, cmd := range cmds {
		if out, err := runCmd(cmd[0], cmd[1:]...); err != nil {
			log.Printf("[SYS] %s: %v (%s)", cmd[2], err, out)
		} else {
			log.Printf("[SYS] %s", out)
		}
	}
}
