package main

import (
	"archive/zip"
	"context"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

type Entry struct {
	Name string `json:"n"`
	Path string `json:"p"`
	Dir  bool   `json:"d,omitempty"`
	Size int64  `json:"s"`
	Time int64  `json:"m"` // milliseconds
}

type Place struct {
	Name string `json:"name"`
	Path string `json:"path"`
	Kind string `json:"kind"` // drive or folder
}

type Server struct {
	cfg    *Config
	learnt sync.Map // ip -> time of the last look
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}

func failErr(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, fs.ErrNotExist):
		fail(w, 404, "That file or folder is no longer there")
	case errors.Is(err, fs.ErrPermission):
		fail(w, 403, "The computer doesn't allow reading that")
	default:
		fail(w, 500, "The computer couldn't read that")
	}
}

// ServeHTTP is the whole read-only surface other devices can reach. There is
// deliberately no way to change, upload or delete anything.
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	local := ""
	if a, ok := r.Context().Value(http.LocalAddrContextKey).(net.Addr); ok {
		local = a.String()
	}
	if r.Method != "GET" && r.Method != "HEAD" {
		fail(w, 405, "Read only")
		return
	}
	if r.URL.Path == "/v1/ping" {
		s.ping(w, r, local)
		return
	}
	if !verify(r, s.cfg.key(), local) {
		fail(w, 401, "Wrong device key")
		return
	}
	s.learn(r.RemoteAddr)
	p := r.URL.Query().Get("path")
	switch r.URL.Path {
	case "/v1/roots":
		writeJSON(w, 200, map[string]any{"places": places()})
	case "/v1/peers":
		writeJSON(w, 200, map[string]any{"peers": s.cfg.peers(), "candidates": tailnetPeers()})
	case "/v1/list", "/v1/file", "/v1/zip":
		if !filepath.IsAbs(p) {
			fail(w, 400, "Bad path")
			return
		}
		p = filepath.Clean(p)
		switch r.URL.Path {
		case "/v1/list":
			list(w, p)
		case "/v1/file":
			file(w, r, p)
		default:
			zipDir(w, r, p)
		}
	default:
		fail(w, 404, "Not found")
	}
}

func (s *Server) ping(w http.ResponseWriter, r *http.Request, local string) {
	c := r.URL.Query().Get("c")
	if !isHex(c) {
		fail(w, 400, "Bad request")
		return
	}
	now := time.Now().Unix()
	s.cfg.mu.Lock()
	s.cfg.fresh()
	id, name, key := s.cfg.ID, s.cfg.Name, s.cfg.Key
	s.cfg.mu.Unlock()
	writeJSON(w, 200, map[string]any{"app": "downloader-ultra", "v": 1, "id": id, "name": name, "os": osName(),
		"now": now, "proof": proof(key, local, c, id, now)})
}

// learn looks back at a device that just used the right key, so adding a device on one side is enough.
func (s *Server) learn(remote string) {
	ip, _, err := net.SplitHostPort(remote)
	if err != nil {
		return
	}
	if t, ok := s.learnt.Load(ip); ok && time.Since(t.(time.Time)) < time.Minute {
		return
	}
	s.learnt.Store(ip, time.Now())
	go func() {
		if p, err := ping(ip, s.cfg.key(), 5*time.Second); err == nil {
			s.cfg.remember(p)
		}
	}()
}

func places() []Place {
	var out []Place
	add := func(name, path, kind string) {
		if st, err := os.Stat(path); err == nil && st.IsDir() {
			out = append(out, Place{name, path, kind})
		}
	}
	if h, err := os.UserHomeDir(); err == nil {
		add("Home", h, "folder")
		for _, d := range []string{"Desktop", "Documents", "Downloads", "Pictures", "Videos", "Music"} {
			add(d, filepath.Join(h, d), "folder")
		}
	}
	if runtime.GOOS == "windows" {
		for c := 'C'; c <= 'Z'; c++ {
			add("Drive "+string(c)+":", string(c)+`:\`, "drive")
		}
	} else {
		add("Whole disk", "/", "drive")
		add("Mounted drives", "/mnt", "drive")
		add("Removable drives", "/media", "drive")
	}
	return out
}

func list(w http.ResponseWriter, dir string) {
	items, err := os.ReadDir(dir)
	if err != nil {
		failErr(w, err)
		return
	}
	out := make([]Entry, 0, len(items))
	for _, it := range items {
		full := filepath.Join(dir, it.Name())
		st, err := os.Stat(full) // follows links
		if err != nil || !(st.IsDir() || st.Mode().IsRegular()) {
			continue
		}
		e := Entry{Name: it.Name(), Path: full, Dir: st.IsDir(), Time: st.ModTime().UnixMilli()}
		if !e.Dir {
			e.Size = st.Size()
		}
		out = append(out, e)
	}
	writeJSON(w, 200, map[string]any{"path": dir, "entries": out})
}

func attachment(name string) string {
	ascii := strings.Map(func(r rune) rune {
		if r < 32 || r > 126 || r == '"' || r == '\\' {
			return '_'
		}
		return r
	}, name)
	return `attachment; filename="` + ascii + `"; filename*=UTF-8''` + strings.ReplaceAll(url.QueryEscape(name), "+", "%20")
}

func file(w http.ResponseWriter, r *http.Request, p string) {
	st, err := os.Stat(p) // before opening: opening a pipe would hang
	if err != nil {
		failErr(w, err)
		return
	}
	if !st.Mode().IsRegular() {
		fail(w, 400, "That isn't a file")
		return
	}
	f, err := os.Open(p)
	if err != nil {
		failErr(w, err)
		return
	}
	defer f.Close()
	// The link carries the version that was listed, so pieces of two versions are never mixed.
	if v := r.URL.Query().Get("m"); v != "" && v != strconv.FormatInt(st.ModTime().UnixMilli(), 10) {
		fail(w, 409, "The file has changed since it was listed. Open the folder again")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", attachment(filepath.Base(p)))
	w.Header().Set("Cache-Control", "no-store")
	http.ServeContent(w, r, "", time.Time{}, f)
}

// zipDir streams a folder as a zip, uncompressed: most big files are compressed already.
func zipDir(w http.ResponseWriter, r *http.Request, dir string) {
	if _, err := os.ReadDir(dir); err != nil {
		failErr(w, err)
		return
	}
	base := filepath.Base(dir)
	if base == "/" || strings.HasSuffix(base, `\`) || strings.HasSuffix(base, ":") {
		base = "drive"
	}
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", attachment(base+".zip"))
	w.Header().Set("Cache-Control", "no-store")
	if r.Method == "HEAD" {
		return
	}
	z := zip.NewWriter(w)
	err := filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if r.Context().Err() != nil {
			return r.Context().Err()
		}
		if err != nil {
			if d != nil && d.IsDir() {
				return fs.SkipDir
			}
			return nil // unreadable: leave it out
		}
		rel, e := filepath.Rel(dir, p)
		if e != nil || rel == "." {
			return nil
		}
		name := filepath.ToSlash(filepath.Join(base, rel))
		st, e := d.Info()
		if e != nil {
			return nil
		}
		if d.IsDir() {
			_, e := z.CreateHeader(&zip.FileHeader{Name: name + "/", Modified: st.ModTime()})
			return e
		}
		if !st.Mode().IsRegular() {
			return nil
		}
		f, e := os.Open(p)
		if e != nil {
			return nil
		}
		defer f.Close()
		out, e := z.CreateHeader(&zip.FileHeader{Name: name, Method: zip.Store, Modified: st.ModTime()})
		if e != nil {
			return e
		}
		_, e = io.Copy(out, f)
		return e
	})
	if err == nil {
		err = z.Close()
	}
	if err != nil {
		panic(http.ErrAbortHandler) // cut the connection, so a broken zip is never taken for a whole one
	}
}

// keepServing listens on the Tailscale address and follows it when it goes away or changes.
func (s *Server) keepServing(ctx context.Context, onAddr func(string)) {
	var srv *http.Server
	var ln net.Listener
	cur := ""
	dead := make(chan net.Listener, 4)
	t := time.NewTicker(10 * time.Second)
	defer t.Stop()
	stop := func() {
		if srv != nil {
			srv.Close()
		}
		srv, ln, cur = nil, nil, ""
	}
	lastErr := ""
	for {
		ip := tailscaleIP()
		if ip != cur {
			stop()
			if ip != "" {
				l, err := net.Listen("tcp4", hostOf(ip))
				if err != nil {
					if err.Error() != lastErr {
						log.Print("can't share yet: ", err)
						lastErr = err.Error()
					}
				} else {
					lastErr = ""
					srv = &http.Server{Handler: s, ReadHeaderTimeout: 15 * time.Second, IdleTimeout: 60 * time.Second}
					ln, cur = l, ip
					go func(h *http.Server, l net.Listener) {
						_ = h.Serve(l)
						select {
						case dead <- l:
						default:
						}
					}(srv, l)
				}
			}
			onAddr(cur)
		}
		select {
		case <-ctx.Done():
			stop()
			return
		case l := <-dead:
			if l == ln {
				stop()
				onAddr("")
			}
			select { // don't spin if listening keeps failing
			case <-time.After(time.Second):
			case <-ctx.Done():
				return
			}
		case <-t.C:
		}
	}
}
