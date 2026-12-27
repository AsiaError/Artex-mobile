//go:build android_mobile

package main

import (
	"context"
	"net"
	"os"
	"strings"
	"time"
)

func init() {
	// Android does not expose /etc/resolv.conf to app processes. When the
	// standard resolver file is missing, configure Go's pure-Go DNS resolver
	// with ARTEX_DNS_SERVER (or public fallback DNS servers) so outbound LLM,
	// webhook, and target lookups work inside the standalone APK runtime.
	if _, err := os.Stat("/etc/resolv.conf"); err == nil {
		return
	}
	servers := parseDNSServers(os.Getenv("ARTEX_DNS_SERVER"))
	if len(servers) == 0 {
		servers = []string{"1.1.1.1:53", "8.8.8.8:53", "9.9.9.9:53"}
	}
	dialer := &net.Dialer{Timeout: 5 * time.Second}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			var lastErr error
			for _, addr := range servers {
				conn, err := dialer.DialContext(ctx, network, addr)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}

func parseDNSServers(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	var out []string
	for _, part := range strings.Split(raw, ",") {
		addr := strings.TrimSpace(part)
		if addr == "" {
			continue
		}
		if _, _, err := net.SplitHostPort(addr); err != nil {
			addr = net.JoinHostPort(addr, "53")
		}
		out = append(out, addr)
	}
	return out
}
