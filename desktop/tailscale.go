package main

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"time"
)

// tailscaleIP finds this machine's Tailscale address, or "" while Tailscale is off.
// The interface name is checked too: some mobile networks hand out 100.64.x.x addresses
// themselves, and files must never be offered there.
func tailscaleIP() string {
	if v := os.Getenv("ULTRA_ADDR"); v != "" { // tests
		return v
	}
	ifs, err := net.Interfaces()
	if err != nil {
		return ""
	}
	for _, i := range ifs {
		n := strings.ToLower(i.Name)
		if i.Flags&net.FlagUp == 0 {
			continue
		}
		if !strings.Contains(n, "tailscale") && !(runtime.GOOS == "darwin" && strings.HasPrefix(n, "utun")) {
			continue
		}
		addrs, _ := i.Addrs()
		for _, a := range addrs {
			if ipn, ok := a.(*net.IPNet); ok && isTailnetIP(ipn.IP) {
				return ipn.IP.String()
			}
		}
	}
	return ""
}

func tailscaleCLI() string {
	if p, err := exec.LookPath("tailscale"); err == nil {
		return p
	}
	for _, p := range []string{
		`C:\Program Files\Tailscale\tailscale.exe`,
		"/Applications/Tailscale.app/Contents/MacOS/Tailscale",
	} {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	return ""
}

// tailnetPeers lists the addresses of the other online machines on the tailnet.
func tailnetPeers() []string {
	if v := os.Getenv("ULTRA_CANDIDATES"); v != "" { // tests
		return strings.Split(v, ",")
	}
	cli := tailscaleCLI()
	if cli == "" || os.Getenv("ULTRA_ADDR") != "" {
		return nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, cli, "status", "--json")
	hideWindow(cmd)
	out, err := cmd.Output()
	if err != nil {
		return nil
	}
	var st struct {
		Peer map[string]struct {
			TailscaleIPs []string
			Online       bool
		}
	}
	if json.Unmarshal(out, &st) != nil {
		return nil
	}
	var ips []string
	for _, p := range st.Peer {
		if !p.Online {
			continue
		}
		for _, s := range p.TailscaleIPs {
			if ip := net.ParseIP(s); ip != nil && isTailnetIP(ip) {
				ips = append(ips, s)
				break
			}
		}
	}
	return ips
}
