package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func device(t *testing.T, ip, key string) (*Config, *Server) {
	t.Helper()
	c := &Config{path: filepath.Join(t.TempDir(), "config.json"), ID: randomHex(8), Name: "dev " + ip, Key: key}
	if err := c.save(); err != nil {
		t.Fatal(err)
	}
	t.Setenv("ULTRA_ADDR", ip)
	s := &Server{cfg: c}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	up := make(chan string, 4)
	go s.keepServing(ctx, func(ip string) { up <- ip })
	select {
	case got := <-up:
		if got != ip {
			t.Fatalf("serving on %q", got)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("did not start")
	}
	return c, s
}

func fetch(t *testing.T, p Peer, key, path string, q url.Values, rng string) (*http.Response, []byte) {
	t.Helper()
	r, err := peerRequest(context.Background(), p, key, "GET", path, q)
	if err != nil {
		t.Fatal(err)
	}
	if rng != "" {
		r.Header.Set("Range", rng)
	}
	res, err := client.Do(r)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	b, err := io.ReadAll(res.Body)
	if err != nil {
		t.Fatal(err)
	}
	return res, b
}

func TestKeys(t *testing.T) {
	k := newKey()
	if normKey(strings.ToLower(showKey(k))) != k || normKey("short") != "" || normKey(k+"A") != "" || normKey("0"+k[1:]) != "" {
		t.Fatal("key handling")
	}
}

func TestTwoDevices(t *testing.T) {
	key := newKey()
	b, _ := device(t, "127.0.0.2", key)
	a, _ := device(t, "127.0.0.3", newKey())

	// Pairing: refused without the right key, accepted with it, and the key is adopted.
	if _, err := addDevice(a, "127.0.0.2", ""); err == nil || !strings.Contains(err.Error(), "different key") {
		t.Fatal(err)
	}
	if _, err := addDevice(a, "127.0.0.2", newKey()); err == nil {
		t.Fatal("wrong key accepted")
	}
	p, err := addDevice(a, "127.0.0.2", showKey(key))
	if err != nil || a.key() != key || len(a.peers()) != 1 {
		t.Fatal(err, a.peers())
	}

	dir := t.TempDir()
	data := bytes.Repeat([]byte("0123456789abcdef"), 70000)
	name := "ಕನ್ನಡ फ़ाइल & 100% #1 +.html"
	os.Mkdir(filepath.Join(dir, "sub"), 0o755)
	os.WriteFile(filepath.Join(dir, name), data, 0o644)
	os.WriteFile(filepath.Join(dir, "sub", "empty.txt"), nil, 0o644)
	os.Symlink(dir, filepath.Join(dir, "sub", "loop"))

	raw, err := getJSON(p, key, "/v1/list", url.Values{"path": {dir}})
	if err != nil {
		t.Fatal(err)
	}
	var l struct{ Entries []Entry }
	json.Unmarshal(raw, &l)
	if len(l.Entries) != 2 {
		t.Fatal(string(raw))
	}
	full := url.Values{"path": {filepath.Join(dir, name)}}
	res, got := fetch(t, p, key, "/v1/file", full, "")
	if res.StatusCode != 200 || sha256.Sum256(got) != sha256.Sum256(data) {
		t.Fatal(res.Status, len(got))
	}
	res, got = fetch(t, p, key, "/v1/file", full, "bytes=5-9")
	if res.StatusCode != 206 || string(got) != "56789" {
		t.Fatal(res.Status, string(got))
	}
	res, got = fetch(t, p, key, "/v1/file", url.Values{"path": {filepath.Join(dir, "sub", "empty.txt")}}, "bytes=0-0")
	if res.StatusCode != 200 || len(got) != 0 {
		t.Fatal("empty file", res.Status)
	}
	full.Set("m", "1")
	if res, _ = fetch(t, p, key, "/v1/file", full, ""); res.StatusCode != 409 {
		t.Fatal("changed file", res.Status)
	}
	res, got = fetch(t, p, key, "/v1/zip", url.Values{"path": {dir}}, "")
	z, err := zip.NewReader(bytes.NewReader(got), int64(len(got)))
	if err != nil || len(z.File) != 3 {
		t.Fatal("zip", err, res.Status)
	}

	// The refusals that keep everyone else out.
	u := "http://" + hostOf(p.IP) + "/v1/list?path=" + url.QueryEscape(dir)
	plain, _ := http.Get(u)
	if plain.StatusCode != 401 {
		t.Fatal("unsigned request answered", plain.Status)
	}
	if res, _ = fetch(t, p, newKey(), "/v1/list", url.Values{"path": {dir}}, ""); res.StatusCode != 401 {
		t.Fatal("wrong key answered", res.Status)
	}
	old := p
	old.Offset = -3600
	if res, _ = fetch(t, old, key, "/v1/list", url.Values{"path": {dir}}, ""); res.StatusCode != 401 {
		t.Fatal("old request answered", res.Status)
	}
	r, _ := peerRequest(context.Background(), p, key, "GET", "/v1/list", url.Values{"path": {"/nowhere"}})
	r.URL.RawQuery = "path=" + url.QueryEscape(dir) // signature is for another path
	if x, _ := client.Do(r); x.StatusCode != 401 {
		t.Fatal("tampered request answered", x.Status)
	}
	r, _ = peerRequest(context.Background(), p, key, "GET", "/v1/roots", nil)
	r.URL.Host = hostOf("127.0.0.3") // signature is for another device
	if x, _ := client.Do(r); x.StatusCode != 401 {
		t.Fatal("redirected request answered", x.Status)
	}
	r, _ = peerRequest(context.Background(), p, key, "DELETE", "/v1/file", full)
	if x, _ := client.Do(r); x.StatusCode != 405 {
		t.Fatal("write answered", x.Status)
	}
	_ = b
}

func TestConfigSharedBetweenProcesses(t *testing.T) {
	t.Setenv("ULTRA_CONFIG", t.TempDir())
	a, err := loadConfig()
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(20 * time.Millisecond)
	b, _ := loadConfig()
	k := newKey()
	b.update(func() { b.Key = k })
	b.remember(Peer{ID: "x", Name: "X", IP: "100.64.0.9"})
	if a.key() != k || len(a.peers()) != 1 {
		t.Fatal("running copy missed the change")
	}
}
