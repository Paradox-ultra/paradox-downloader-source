package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"
)

type Peer struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	OS     string `json:"os"`
	IP     string `json:"ip"`
	Offset int64  `json:"offset,omitempty"` // their clock minus ours, in seconds
}

type Config struct {
	mu    sync.Mutex
	path  string
	read  time.Time // modification time of the file when last read or written
	ID    string    `json:"id"`
	Name  string    `json:"name"`
	Key   string    `json:"key"`
	Peers []Peer    `json:"peers"`
}

func configPath() (string, error) {
	if d := os.Getenv("ULTRA_CONFIG"); d != "" {
		return filepath.Join(d, "config.json"), nil
	}
	d, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(d, "DownloaderUltra", "config.json"), nil
}

func loadConfig() (*Config, error) {
	p, err := configPath()
	if err != nil {
		return nil, err
	}
	c := &Config{path: p}
	b, err := os.ReadFile(p)
	if err == nil {
		if err := json.Unmarshal(b, c); err != nil {
			return nil, err // never replace a config (and its key) that can't be read
		}
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	changed := false
	if c.ID == "" {
		c.ID, changed = randomHex(8), true
	}
	if c.Name == "" {
		h, _ := os.Hostname()
		if h == "" {
			h = "Computer"
		}
		c.Name, changed = h, true
	}
	if normKey(c.Key) == "" {
		c.Key, changed = newKey(), true
	}
	c.Key = normKey(c.Key)
	if changed {
		if err := c.save(); err != nil {
			return nil, err
		}
	}
	c.stamp()
	return c, nil
}

// save must be called with mu held (or before the config is shared).
func (c *Config) save() error {
	if err := os.MkdirAll(filepath.Dir(c.path), 0o700); err != nil {
		return err
	}
	b, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	tmp := c.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	if err := os.Rename(tmp, c.path); err != nil {
		return err
	}
	c.stamp()
	return nil
}

func (c *Config) stamp() {
	if st, err := os.Stat(c.path); err == nil {
		c.read = st.ModTime()
	}
}

// fresh picks up changes written by another copy ("add" and "key" on the command line
// while the service runs). Must be called with mu held.
func (c *Config) fresh() {
	st, err := os.Stat(c.path)
	if err != nil || st.ModTime().Equal(c.read) {
		return
	}
	b, err := os.ReadFile(c.path)
	if err != nil {
		return
	}
	var n Config
	if json.Unmarshal(b, &n) != nil || normKey(n.Key) == "" || n.ID == "" {
		return
	}
	c.ID, c.Name, c.Key, c.Peers, c.read = n.ID, n.Name, n.Key, n.Peers, st.ModTime()
}

func (c *Config) key() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.fresh()
	return c.Key
}

func (c *Config) name() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.fresh()
	return c.Name
}

func (c *Config) update(f func()) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.fresh()
	f()
	return c.save()
}

func (c *Config) peers() []Peer {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.fresh()
	return append([]Peer(nil), c.Peers...)
}

func (c *Config) peer(id string) (Peer, bool) {
	for _, p := range c.peers() {
		if p.ID == id {
			return p, true
		}
	}
	return Peer{}, false
}

// remember adds a verified device, or refreshes it when its address or name changed.
func (c *Config) remember(p Peer) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.fresh()
	if p.ID == c.ID {
		return
	}
	kept := c.Peers[:0:0]
	found := false
	for _, o := range c.Peers {
		if o.ID == p.ID {
			if o == p {
				return
			}
			kept, found = append(kept, p), true
		} else if o.IP != p.IP { // an address belongs to one device: drop a reinstalled device's old entry
			kept = append(kept, o)
		}
	}
	if !found {
		kept = append(kept, p)
	}
	c.Peers = kept
	_ = c.save()
}

func osName() string {
	switch runtime.GOOS {
	case "windows":
		return "windows"
	case "darwin":
		return "mac"
	}
	return "linux"
}
