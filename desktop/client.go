package main

import (
	"context"
	"crypto/hmac"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

var errOtherKey = errors.New("that device uses a different key")

var client = &http.Client{
	Transport: &http.Transport{ // no proxy: peers are reached directly over Tailscale
		DialContext:           (&net.Dialer{Timeout: 8 * time.Second}).DialContext,
		ResponseHeaderTimeout: 30 * time.Second,
		IdleConnTimeout:       60 * time.Second,
		MaxIdleConnsPerHost:   8,
	},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func hostOf(ip string) string { return net.JoinHostPort(ip, strconv.Itoa(Port)) }

// resolve turns a Tailscale address or machine name into an address.
func resolve(addr string) (string, error) {
	addr = strings.TrimSpace(addr)
	if addr == "" {
		return "", errors.New("enter the device's Tailscale address or name")
	}
	ok := func(ip net.IP) bool { return isTailnetIP(ip) || (os.Getenv("ULTRA_ADDR") != "" && ip.IsLoopback()) }
	if ip := net.ParseIP(addr); ip != nil {
		if !ok(ip) {
			return "", errors.New("that isn't a Tailscale address (they start with 100.)")
		}
		return ip.String(), nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip4", addr)
	if err != nil {
		return "", fmt.Errorf("can't find a device called %q on Tailscale", addr)
	}
	for _, ip := range ips {
		if ok(ip) {
			return ip.String(), nil
		}
	}
	return "", fmt.Errorf("%q isn't on your Tailscale network", addr)
}

// ping asks who is at an address and checks that it holds the same key.
// On errOtherKey the returned peer still carries its name.
func ping(ip, key string, timeout time.Duration) (Peer, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	nonce := randomHex(16)
	req, err := http.NewRequestWithContext(ctx, "GET", "http://"+hostOf(ip)+"/v1/ping?c="+nonce, nil)
	if err != nil {
		return Peer{}, err
	}
	res, err := client.Do(req)
	if err != nil {
		return Peer{}, errors.New("no answer. Check that it's on, Tailscale is connected and Downloader Ultra is sharing")
	}
	defer res.Body.Close()
	var a struct {
		App, ID, Name, OS, Proof string
		Now                      int64
	}
	if res.StatusCode != 200 || json.NewDecoder(io.LimitReader(res.Body, 1<<16)).Decode(&a) != nil || a.App != "downloader-ultra" {
		return Peer{}, errors.New("something else is answering at that address")
	}
	p := Peer{ID: a.ID, Name: a.Name, OS: a.OS, IP: ip}
	if !hmac.Equal([]byte(a.Proof), []byte(proof(key, hostOf(ip), nonce, a.ID, a.Now))) {
		return p, errOtherKey
	}
	if o := a.Now - time.Now().Unix(); o > 5 || o < -5 {
		p.Offset = o
	}
	return p, nil
}

func peerRequest(ctx context.Context, p Peer, key, method, path string, q url.Values) (*http.Request, error) {
	u := "http://" + hostOf(p.IP) + path
	if len(q) > 0 {
		u += "?" + strings.ReplaceAll(q.Encode(), "+", "%20")
	}
	req, err := http.NewRequestWithContext(ctx, method, u, nil)
	if err != nil {
		return nil, err
	}
	sign(req, key, p.Offset)
	return req, nil
}

func peerError(res *http.Response) error {
	var e struct{ Error string }
	_ = json.NewDecoder(io.LimitReader(res.Body, 1<<16)).Decode(&e)
	if res.StatusCode == 401 {
		return errOtherKey
	}
	if e.Error != "" {
		return errors.New(e.Error)
	}
	return fmt.Errorf("device answered HTTP %d", res.StatusCode)
}

// getJSON returns the raw JSON answer of a signed request.
func getJSON(p Peer, key, path string, q url.Values) (json.RawMessage, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	req, err := peerRequest(ctx, p, key, "GET", path, q)
	if err != nil {
		return nil, err
	}
	res, err := client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("%s isn't answering", p.Name)
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil, peerError(res)
	}
	b, err := io.ReadAll(io.LimitReader(res.Body, 64<<20))
	return b, err
}

type Status struct {
	Peer
	Online   bool `json:"online"`
	OtherKey bool `json:"otherKey"`
}

// refresh pings every known device, then looks for new ones on the tailnet and in the
// lists of the devices that answered.
func refresh(c *Config) []Status {
	key, self := c.key(), tailscaleIP()
	known := c.peers()
	out := make([]Status, len(known))
	seen := map[string]bool{self: true}
	var mu sync.Mutex
	var cand []string
	add := func(ip string) {
		if parsed := net.ParseIP(ip); parsed == nil || (!isTailnetIP(parsed) && os.Getenv("ULTRA_ADDR") == "") {
			return
		}
		mu.Lock()
		if !seen[ip] {
			seen[ip] = true
			cand = append(cand, ip)
		}
		mu.Unlock()
	}
	for _, p := range known {
		seen[p.IP] = true
	}
	var wg sync.WaitGroup
	for i, p := range known {
		wg.Add(1)
		go func() {
			defer wg.Done()
			out[i] = Status{Peer: p}
			n, err := ping(p.IP, key, 5*time.Second)
			if err == errOtherKey {
				out[i].OtherKey = true
				return
			}
			if err != nil || n.ID != p.ID {
				return
			}
			out[i] = Status{Peer: n, Online: true}
			c.remember(n)
			var l struct {
				Peers      []Peer
				Candidates []string
			}
			if b, err := getJSON(n, key, "/v1/peers", nil); err == nil && json.Unmarshal(b, &l) == nil {
				for _, x := range l.Peers {
					add(x.IP)
				}
				for _, ip := range l.Candidates {
					add(ip)
				}
			}
		}()
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		for _, ip := range tailnetPeers() {
			add(ip)
		}
	}()
	wg.Wait()
	for _, ip := range cand {
		wg.Add(1)
		go func() {
			defer wg.Done()
			p, err := ping(ip, key, 4*time.Second)
			if err != nil || p.ID == c.ID {
				return
			}
			c.remember(p)
			mu.Lock()
			defer mu.Unlock()
			for i := range out {
				if out[i].ID == p.ID { // same device at a new address
					out[i] = Status{Peer: p, Online: true}
					return
				}
			}
			out = append(out, Status{Peer: p, Online: true})
		}()
	}
	wg.Wait()
	return out
}

// addDevice checks an address and remembers the device. A key typed along with it
// replaces this computer's key once it is proven to be right.
func addDevice(c *Config, addr, typed string) (Peer, error) {
	key := c.key()
	if strings.TrimSpace(typed) != "" {
		if key = normKey(typed); key == "" {
			return Peer{}, errors.New("that isn't a device key. It has 16 letters and numbers")
		}
	}
	ip, err := resolve(addr)
	if err != nil {
		return Peer{}, err
	}
	if ip == tailscaleIP() {
		return Peer{}, errors.New("that's this computer's own address")
	}
	p, err := ping(ip, key, 10*time.Second)
	if err == errOtherKey {
		if typed != "" {
			return p, fmt.Errorf("that key doesn't match the one on %s", p.Name)
		}
		return p, fmt.Errorf("%s uses a different key. Enter the key shown on it", p.Name)
	}
	if err != nil {
		return p, err
	}
	if key != c.key() {
		if err := c.update(func() { c.Key = key }); err != nil {
			return p, err
		}
	}
	c.remember(p)
	return p, nil
}
