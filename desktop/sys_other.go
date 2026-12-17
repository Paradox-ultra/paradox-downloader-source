//go:build !windows

package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
)

func hideWindow(*exec.Cmd) {}

func attachConsole() {}

func openBrowser(url string) {
	name := "xdg-open"
	if runtime.GOOS == "darwin" {
		name = "open"
	}
	_ = exec.Command(name, url).Start()
}

const hasDesktop = false

func unitPath() (string, error) {
	d, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(d, "systemd", "user", "downloader-ultra.service"), nil
}

func autostart() bool {
	p, err := unitPath()
	if err != nil {
		return false
	}
	_, err = os.Stat(p)
	return err == nil
}

// setAutostart installs a systemd user service, so it needs no root and can only
// read what this user can read.
func setAutostart(on bool) error {
	if runtime.GOOS != "linux" {
		return errors.New("starting by itself is only supported on Windows and Linux")
	}
	p, err := unitPath()
	if err != nil {
		return err
	}
	if !on {
		_ = exec.Command("systemctl", "--user", "disable", "--now", "downloader-ultra").Run()
		if err := os.Remove(p); err != nil && !os.IsNotExist(err) {
			return err
		}
		return nil
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	unit := fmt.Sprintf(`[Unit]
Description=Downloader Ultra: share files with my own devices over Tailscale

[Service]
ExecStart="%s" run --quiet
Restart=always
RestartSec=5

[Install]
WantedBy=default.target
`, exe)
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(p, []byte(unit), 0o644); err != nil {
		return err
	}
	_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
	if out, err := exec.Command("systemctl", "--user", "enable", "downloader-ultra").CombinedOutput(); err != nil {
		return fmt.Errorf("systemctl: %s", out)
	}
	if out, err := exec.Command("systemctl", "--user", "restart", "downloader-ultra").CombinedOutput(); err != nil {
		return fmt.Errorf("systemctl: %s", out)
	}
	return nil
}
