package main

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
)

const runKey = `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`

func hideWindow(c *exec.Cmd) { c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true} }

func openBrowser(url string) {
	c := exec.Command("rundll32", "url.dll,FileProtocolHandler", url)
	_ = c.Start()
}

func autostart() bool {
	c := exec.Command("reg", "query", runKey, "/v", "DownloaderUltra")
	hideWindow(c)
	return c.Run() == nil
}

func setAutostart(on bool) error {
	var c *exec.Cmd
	if on {
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		exe, _ = filepath.Abs(exe)
		c = exec.Command("reg", "add", runKey, "/v", "DownloaderUltra", "/t", "REG_SZ", "/d", `"`+exe+`" run --quiet`, "/f")
	} else {
		if !autostart() {
			return nil
		}
		c = exec.Command("reg", "delete", runKey, "/v", "DownloaderUltra", "/f")
	}
	hideWindow(c)
	if c.Run() != nil {
		return errors.New("Windows refused the change")
	}
	return nil
}

// The Windows build has no console of its own; borrow the one it was started from, if any.
func attachConsole() {
	if _, err := os.Stdout.Stat(); err == nil { // sent to a file or another program
		return
	}
	k := syscall.NewLazyDLL("kernel32.dll")
	if r, _, _ := k.NewProc("AttachConsole").Call(^uintptr(0)); r == 0 {
		return
	}
	if f, err := os.OpenFile("CONOUT$", os.O_RDWR, 0); err == nil {
		os.Stdout, os.Stderr = f, f
	}
}

const hasDesktop = true
