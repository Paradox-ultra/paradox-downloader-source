package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Port every device listens on. It is only opened on the Tailscale address.
const Port = 47810

// maxSkew is how old a signed request may be.
const maxSkew = 10 * time.Minute

// No look-alike characters (0/O, 1/I/L), so a key can be read off one screen and typed on another.
const keyAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
const keyLen = 16

func newKey() string {
	out := make([]byte, 0, keyLen)
	b := make([]byte, 1)
	for len(out) < keyLen {
		if _, err := rand.Read(b); err != nil {
			panic(err)
		}
		if int(b[0]) < 256-256%len(keyAlphabet) { // no modulo bias
			out = append(out, keyAlphabet[int(b[0])%len(keyAlphabet)])
		}
	}
	return string(out)
}

// normKey accepts a key however it was typed (dashes, spaces, lower case); "" if it isn't one.
func normKey(s string) string {
	s = strings.ToUpper(s)
	var b strings.Builder
	for _, r := range s {
		if r == '-' || r == ' ' || r == '\t' || r == '\n' || r == '\r' {
			continue
		}
		if !strings.ContainsRune(keyAlphabet, r) {
			return ""
		}
		b.WriteRune(r)
	}
	if b.Len() != keyLen {
		return ""
	}
	return b.String()
}

func showKey(k string) string {
	var p []string
	for i := 0; i+4 <= len(k); i += 4 {
		p = append(p, k[i:i+4])
	}
	return strings.Join(p, "-")
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

func mac(key, msg string) string {
	h := hmac.New(sha256.New, []byte(key))
	h.Write([]byte(msg))
	return hex.EncodeToString(h.Sum(nil))
}

// signature of a request. The host is the address the request is sent to, so a
// signature made for one device is worthless on another.
func signature(key, method, host, uri, ts string) string {
	return mac(key, method+"\n"+host+"\n"+uri+"\n"+ts)
}

// proof shows in a ping answer that the device holds the same key, without sending it.
func proof(key, host, nonce, id string, now int64) string {
	return mac(key, fmt.Sprintf("pong\n%s\n%s\n%s\n%d", host, nonce, id, now))
}

func sign(r *http.Request, key string, offset int64) {
	ts := strconv.FormatInt(time.Now().Unix()+offset, 10)
	r.Header.Set("X-Ultra-Time", ts)
	r.Header.Set("X-Ultra-Sign", signature(key, r.Method, r.URL.Host, r.URL.RequestURI(), ts))
}

// verify checks a request against the address it arrived on.
func verify(r *http.Request, key, local string) bool {
	ts := r.Header.Get("X-Ultra-Time")
	t, err := strconv.ParseInt(ts, 10, 64)
	if err != nil {
		return false
	}
	d := time.Since(time.Unix(t, 0))
	if d > maxSkew || d < -maxSkew {
		return false
	}
	want := signature(key, r.Method, local, r.RequestURI, ts)
	return hmac.Equal([]byte(want), []byte(r.Header.Get("X-Ultra-Sign")))
}

func isHex(s string) bool {
	if len(s) < 16 || len(s) > 64 {
		return false
	}
	_, err := hex.DecodeString(s)
	return err == nil
}

var tailnet = &net.IPNet{IP: net.IPv4(100, 64, 0, 0).To4(), Mask: net.CIDRMask(10, 32)}

func isTailnetIP(ip net.IP) bool {
	v4 := ip.To4()
	return v4 != nil && tailnet.Contains(v4)
}
