package main

import (
	_ "embed"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"time"
)

//go:embed page.html
var page []byte

// UI is the page for this computer. It only answers on 127.0.0.1.
type UI struct {
	cfg  *Config
	quit func()
	addr atomic.Value // the Tailscale address being shared on, or ""
}

func uiHost() string {
	if v := os.Getenv("ULTRA_UI"); v != "" {
		return v
	}
	return "127.0.0.1:47811"
}

func (u *UI) url() string { return "http://" + uiHost() + "/" }

// start returns false when another copy is already running.
func (u *UI) start() (bool, error) {
	l, err := net.Listen("tcp4", uiHost())
	if err != nil {
		res, e := (&http.Client{Timeout: 3 * time.Second}).Get(u.url())
		if e == nil {
			defer res.Body.Close()
			if res.Header.Get("X-Ultra") == "1" {
				return false, nil
			}
		}
		return false, err
	}
	go func() { _ = (&http.Server{Handler: u, ReadHeaderTimeout: 10 * time.Second}).Serve(l) }()
	return true, nil
}

func (u *UI) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("X-Ultra", "1")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
	// Only this page may talk to it: other sites are refused, also when they point a
	// name of their own at 127.0.0.1.
	if r.Host != uiHost() {
		fail(w, 403, "Open "+u.url())
		return
	}
	site := r.Header.Get("Sec-Fetch-Site")
	if site == "cross-site" || site == "same-site" {
		if r.URL.Path != "/" {
			fail(w, 403, "Not from another page")
			return
		}
	}
	if r.Method == "POST" {
		if r.Header.Get("X-Ultra-Page") != "1" {
			fail(w, 403, "Not from another page")
			return
		}
		u.post(w, r)
		return
	}
	if r.Method != "GET" {
		fail(w, 405, "Not allowed")
		return
	}
	q := r.URL.Query()
	switch r.URL.Path {
	case "/":
		h.Set("Content-Type", "text/html; charset=utf-8")
		h.Set("Cache-Control", "no-store")
		_, _ = w.Write(page)
	case "/ui/me":
		ip, _ := u.addr.Load().(string)
		writeJSON(w, 200, map[string]any{"name": u.cfg.name(), "key": showKey(u.cfg.key()), "ip": ip,
			"autostart": autostart(), "version": version})
	case "/ui/devices":
		writeJSON(w, 200, map[string]any{"devices": refresh(u.cfg)})
	case "/ui/roots", "/ui/list":
		p, ok := u.cfg.peer(q.Get("id"))
		if !ok {
			fail(w, 404, "That device isn't in your list")
			return
		}
		v := url.Values{}
		if r.URL.Path == "/ui/list" {
			v.Set("path", q.Get("path"))
		}
		b, err := getJSON(p, u.cfg.key(), strings.Replace(r.URL.Path, "/ui/", "/v1/", 1), v)
		if err != nil {
			fail(w, 502, err.Error())
			return
		}
		writeJSON(w, 200, b)
	case "/ui/get":
		u.get(w, r)
	default:
		fail(w, 404, "Not found")
	}
}

// get passes a file through to the browser, which saves it like any download.
func (u *UI) get(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	p, ok := u.cfg.peer(q.Get("id"))
	if !ok {
		fail(w, 404, "That device isn't in your list")
		return
	}
	path, v := "/v1/file", url.Values{"path": {q.Get("path")}}
	if q.Get("zip") == "1" {
		path = "/v1/zip"
	} else if q.Get("m") != "" {
		v.Set("m", q.Get("m"))
	}
	req, err := peerRequest(r.Context(), p, u.cfg.key(), "GET", path, v)
	if err != nil {
		fail(w, 400, "Bad path")
		return
	}
	if rg := r.Header.Get("Range"); rg != "" {
		req.Header.Set("Range", rg)
	}
	res, err := client.Do(req)
	if err != nil {
		fail(w, 502, p.Name+" isn't answering")
		return
	}
	defer res.Body.Close()
	if res.StatusCode != 200 && res.StatusCode != 206 {
		fail(w, 502, peerError(res).Error())
		return
	}
	for _, k := range []string{"Content-Length", "Content-Range", "Accept-Ranges", "Content-Disposition"} {
		if x := res.Header.Get(k); x != "" {
			w.Header().Set(k, x)
		}
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	// Lets the browser resume: the version in the link names the exact file.
	if q.Get("m") != "" {
		w.Header().Set("ETag", `"`+mac("etag", p.ID+"\n"+q.Get("path")+"\n"+q.Get("m"))[:32]+`"`)
	}
	w.WriteHeader(res.StatusCode)
	if _, err := io.Copy(w, res.Body); err != nil {
		panic(http.ErrAbortHandler)
	}
}

func (u *UI) post(w http.ResponseWriter, r *http.Request) {
	var b struct {
		Addr, Key, ID, Name string
		On                  bool
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&b); err != nil {
		fail(w, 400, "Bad request")
		return
	}
	var err error
	switch r.URL.Path {
	case "/ui/add":
		_, err = addDevice(u.cfg, b.Addr, b.Key)
	case "/ui/forget":
		err = u.cfg.update(func() {
			kept := u.cfg.Peers[:0:0]
			for _, p := range u.cfg.Peers {
				if p.ID != b.ID {
					kept = append(kept, p)
				}
			}
			u.cfg.Peers = kept
		})
	case "/ui/key":
		k := normKey(b.Key)
		if k == "" {
			fail(w, 400, "That isn't a device key. It has 16 letters and numbers")
			return
		}
		err = u.cfg.update(func() { u.cfg.Key = k })
	case "/ui/newkey":
		err = u.cfg.update(func() { u.cfg.Key = newKey() })
	case "/ui/name":
		n := strings.TrimSpace(b.Name)
		if n == "" || len(n) > 60 {
			fail(w, 400, "Use a name of up to 60 letters")
			return
		}
		err = u.cfg.update(func() { u.cfg.Name = n })
	case "/ui/autostart":
		err = setAutostart(b.On)
	case "/ui/quit":
		writeJSON(w, 200, map[string]bool{"ok": true})
		go func() { time.Sleep(300 * time.Millisecond); u.quit() }()
		return
	default:
		fail(w, 404, "Not found")
		return
	}
	if err != nil {
		m := err.Error()
		fail(w, 400, strings.ToUpper(m[:1])+m[1:])
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}
