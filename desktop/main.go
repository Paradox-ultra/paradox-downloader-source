// Downloader Ultra for computers: makes this machine's files reachable from your own
// devices over Tailscale, and theirs from here. Read only, one shared key.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

var version = "dev"

const usage = `Downloader Ultra ` + `for computers

  downloader-ultra                    share this computer and open the page
  downloader-ultra run [--ui|--quiet] share this computer, with or without the page
  downloader-ultra key [KEY]          show this computer's device key, or set it
  downloader-ultra add ADDRESS [KEY]  add a device by Tailscale address or name
  downloader-ultra devices            list your devices
  downloader-ultra ls DEVICE [PATH]   list a folder on a device
  downloader-ultra get DEVICE PATH    download a file, or a folder as a zip, to here
  downloader-ultra autostart on|off   start by itself when the computer starts
`

func main() {
	attachConsole()
	log.SetFlags(log.Ltime)
	c, err := loadConfig()
	if err != nil {
		die(err)
	}
	args := os.Args[1:]
	cmd := ""
	if len(args) > 0 {
		cmd, args = args[0], args[1:]
	}
	switch cmd {
	case "":
		run(c, hasDesktop, hasDesktop)
	case "run":
		ui, open := hasDesktop, hasDesktop
		for _, a := range args {
			if a == "--ui" {
				ui, open = true, false
			}
			if a == "--quiet" {
				ui, open = hasDesktop, false
			}
		}
		run(c, ui, open)
	case "key":
		if len(args) > 0 {
			k := normKey(strings.Join(args, ""))
			if k == "" {
				die(errors.New("that isn't a device key. It has 16 letters and numbers"))
			}
			if err := c.update(func() { c.Key = k }); err != nil {
				die(err)
			}
			fmt.Println("Key saved.")
			return
		}
		fmt.Println(showKey(c.key()))
	case "add":
		if len(args) < 1 {
			die(errors.New("give the device's Tailscale address or name"))
		}
		before := c.key()
		p, err := addDevice(c, args[0], strings.Join(args[1:], ""))
		if err != nil {
			die(err)
		}
		fmt.Printf("Added %s (%s)\n", p.Name, p.IP)
		if before != c.key() {
			fmt.Println("This computer now uses that key.")
		}
	case "devices":
		for _, s := range refresh(c) {
			st := "offline"
			if s.Online {
				st = "online"
			} else if s.OtherKey {
				st = "different key"
			}
			fmt.Printf("%-24s %-16s %s\n", s.Name, s.IP, st)
		}
	case "ls", "get":
		if len(args) < 1 || (cmd == "get" && len(args) < 2) {
			die(errors.New("which device and path? See: downloader-ultra help"))
		}
		p, err := find(c, args[0])
		if err != nil {
			die(err)
		}
		path := strings.Join(args[1:], " ")
		if cmd == "ls" {
			err = ls(c, p, path)
		} else {
			err = get(c, p, path)
		}
		if err != nil {
			die(err)
		}
	case "autostart":
		if len(args) != 1 || (args[0] != "on" && args[0] != "off") {
			die(errors.New("say on or off"))
		}
		if err := setAutostart(args[0] == "on"); err != nil {
			die(err)
		}
		fmt.Println("Starts by itself:", args[0])
		if args[0] == "on" && !hasDesktop {
			fmt.Println("To start at boot, before you log in, run once: sudo loginctl enable-linger $USER")
		}
	case "version", "--version":
		fmt.Println(version)
	default:
		fmt.Print(usage)
	}
}

func die(err error) {
	fmt.Fprintln(os.Stderr, "Error:", err)
	os.Exit(1)
}

func run(c *Config, ui, open bool) {
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	s := &Server{cfg: c}
	u := &UI{cfg: c, quit: cancel}
	if ui {
		first, err := u.start()
		if err != nil {
			die(err)
		}
		if open {
			openBrowser(u.url())
		}
		if !first { // already running: its page was just opened
			return
		}
		log.Print("page: ", u.url())
	}
	log.Print("device key: ", showKey(c.key()))
	first := true
	s.keepServing(ctx, func(ip string) {
		u.addr.Store(ip)
		if ip != "" {
			log.Print("sharing on ", hostOf(ip))
		} else if tailscaleIP() != "" {
			log.Print("not sharing yet, trying again soon")
		} else if first {
			log.Print("Tailscale isn't connected. Sharing starts when it is.")
		} else {
			log.Print("not sharing: Tailscale is off")
		}
		first = false
	})
}

func find(c *Config, q string) (Peer, error) {
	for _, p := range c.peers() {
		if strings.EqualFold(p.Name, q) || p.IP == q || p.ID == q {
			if n, err := ping(p.IP, c.key(), 8*time.Second); err == nil {
				c.remember(n)
				return n, nil
			} else {
				return p, fmt.Errorf("%s: %w", p.Name, err)
			}
		}
	}
	return Peer{}, fmt.Errorf("no device called %q. See: downloader-ultra devices", q)
}

func listRemote(c *Config, p Peer, path string) ([]Entry, error) {
	b, err := getJSON(p, c.key(), "/v1/list", url.Values{"path": {path}})
	if err != nil {
		return nil, err
	}
	var l struct{ Entries []Entry }
	return l.Entries, json.Unmarshal(b, &l)
}

func ls(c *Config, p Peer, path string) error {
	if path == "" {
		b, err := getJSON(p, c.key(), "/v1/roots", nil)
		if err != nil {
			return err
		}
		var r struct{ Places []Place }
		if err := json.Unmarshal(b, &r); err != nil {
			return err
		}
		for _, x := range r.Places {
			fmt.Printf("%-20s %s\n", x.Name, x.Path)
		}
		return nil
	}
	es, err := listRemote(c, p, path)
	for _, e := range es {
		if e.Dir {
			fmt.Printf("%14s  %s\n", "folder", e.Name)
		} else {
			fmt.Printf("%14d  %s\n", e.Size, e.Name)
		}
	}
	return err
}

func safeName(n string) string {
	n = strings.Map(func(r rune) rune {
		if r < 32 || strings.ContainsRune(`/\:*?"<>|`, r) {
			return '_'
		}
		return r
	}, n)
	if n = strings.TrimSpace(n); n == "" || n == "." || n == ".." {
		return "download"
	}
	return n
}

func get(c *Config, p Peer, path string) error {
	kind, base := "/v1/file", path
	if i := strings.LastIndexAny(base, `/\`); i >= 0 {
		base = base[i+1:]
	}
	if _, err := listRemote(c, p, path); err == nil {
		kind, base = "/v1/zip", base+".zip"
	}
	name := safeName(base)
	if _, err := os.Stat(name); err == nil {
		return fmt.Errorf("%s is already here", name)
	}
	req, err := peerRequest(context.Background(), p, c.key(), "GET", kind, url.Values{"path": {path}})
	if err != nil {
		return err
	}
	res, err := client.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return peerError(res)
	}
	f, err := os.Create(name + ".part")
	if err != nil {
		return err
	}
	n, err := io.Copy(f, res.Body)
	if e := f.Close(); err == nil {
		err = e
	}
	if err != nil {
		os.Remove(name + ".part")
		return err
	}
	if err := os.Rename(name+".part", name); err != nil {
		return err
	}
	abs, _ := filepath.Abs(name)
	fmt.Printf("Saved %s (%d bytes)\n", abs, n)
	return nil
}
