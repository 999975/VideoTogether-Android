package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"time"
)

var uriAttr = regexp.MustCompile(`URI="([^"]+)"`)

type relay struct {
	client *http.Client
	token string
	hosts []string
	public string
}

func main() {
	token := strings.TrimSpace(os.Getenv("RELAY_TOKEN"))
	if len(token) < 32 { panic("RELAY_TOKEN must contain at least 32 characters") }
	var hosts []string
	for _, h := range strings.Split(os.Getenv("RELAY_ALLOWED_HOSTS"), ",") {
		h = strings.ToLower(strings.TrimSpace(h))
		if h != "" { hosts = append(hosts, h) }
	}
	if len(hosts) == 0 { panic("RELAY_ALLOWED_HOSTS must list permitted source domains") }
	public := strings.TrimRight(os.Getenv("RELAY_PUBLIC_URL"), "/")
	if public == "" { public = strings.TrimRight(os.Getenv("RENDER_EXTERNAL_URL"), "/") }
	publicURL, err := url.Parse(public)
	if err != nil || publicURL.Scheme != "https" || publicURL.Host == "" || publicURL.User != nil || (publicURL.Path != "" && publicURL.Path != "/") || publicURL.RawQuery != "" || publicURL.Fragment != "" {
		panic("RELAY_PUBLIC_URL must be an HTTPS origin, for example https://relay.example.com")
	}
	r := &relay{token: token, hosts: hosts, public: public}
	tr := &http.Transport{
		Proxy: nil,
		DialContext: r.safeDial,
		TLSHandshakeTimeout: 10*time.Second,
		ResponseHeaderTimeout: 20*time.Second,
	}
	r.client = &http.Client{Transport: tr, Timeout: 0, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		if len(via) >= 5 { return fmt.Errorf("too many redirects") }
		return r.validate(req.URL)
	}}
	http.HandleFunc("/healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) })
	http.HandleFunc("/proxy", r.handle)
	addr := os.Getenv("ADDR")
	if addr == "" { addr = os.Getenv("PORT") }
	if addr == "" { addr = "8080" }
	if !strings.HasPrefix(addr, ":") && !strings.Contains(addr, ":") { addr = ":" + addr }
	if strings.HasPrefix(addr, ":") { /* already a host-port address */ } else if strings.HasPrefix(addr, "0.0.0.0:") { /* explicit bind address */ }
	s := &http.Server{Addr: addr, ReadHeaderTimeout: 10*time.Second}
	fmt.Println("HLS relay listening on", addr)
	panic(s.ListenAndServe())
}

func (r *relay) authorized(req *http.Request) bool {
	return req.Header.Get("Authorization") == "Bearer "+r.token
}
func (r *relay) allowedHost(host string) bool {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	for _, suffix := range r.hosts {
		if host == suffix || strings.HasSuffix(host, "."+suffix) { return true }
	}
	return false
}
func (r *relay) validate(u *url.URL) error {
	if u == nil || (u.Scheme != "https" && u.Scheme != "http") || u.User != nil { return fmt.Errorf("only http(s) URLs are allowed") }
	if !r.allowedHost(u.Hostname()) { return fmt.Errorf("source host is not allowlisted") }
	port := u.Port()
	if port != "" && port != "80" && port != "443" { return fmt.Errorf("source port is not allowed") }
	return nil
}
func (r *relay) safeDial(ctx context.Context, network, address string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(address); if err != nil { return nil, err }
	if !r.allowedHost(host) { return nil, fmt.Errorf("host not allowlisted") }
	ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host); if err != nil { return nil, err }
	var last error
	for _, ip := range ips {
		a := ip.Unmap()
		if !a.IsGlobalUnicast() || a.IsPrivate() || a.IsLoopback() || a.IsLinkLocalUnicast() || a.IsUnspecified() { continue }
		d := net.Dialer{Timeout: 10*time.Second}
		c, e := d.DialContext(ctx, network, net.JoinHostPort(a.String(), port))
		if e == nil { return c, nil }; last = e
	}
	if last != nil { return nil, last }
	return nil, fmt.Errorf("no public source address")
}
func (r *relay) proxyURL(raw string) string {
	return r.public + "/proxy?url=" + url.QueryEscape(raw)
}
func (r *relay) handle(w http.ResponseWriter, req *http.Request) {
	if !r.authorized(req) { http.Error(w, "unauthorized", http.StatusUnauthorized); return }
	raw := req.URL.Query().Get("url")
	target, err := url.Parse(raw)
	if err != nil || r.validate(target) != nil { http.Error(w, "invalid or disallowed source URL", http.StatusBadRequest); return }
	if req.Method != http.MethodGet && req.Method != http.MethodHead { http.Error(w, "method not allowed", http.StatusMethodNotAllowed); return }
	up, err := http.NewRequestWithContext(req.Context(), req.Method, target.String(), nil)
	if err != nil { http.Error(w, "bad source URL", http.StatusBadRequest); return }
	up.Header.Set("User-Agent", "VideoTogether-HLS-Relay/1.0")
	for _, h := range []string{"Range", "If-Range"} { if v := req.Header.Get(h); v != "" { up.Header.Set(h, v) } }
	resp, err := r.client.Do(up)
	if err != nil { http.Error(w, "upstream request failed", http.StatusBadGateway); return }
	defer resp.Body.Close()
	for _, h := range []string{"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified"} {
		if v := resp.Header.Get(h); v != "" { w.Header().Set(h, v) }
	}
	w.Header().Set("Cache-Control", "no-store")
	if resp.StatusCode < 200 || resp.StatusCode > 599 { http.Error(w, "upstream status", http.StatusBadGateway); return }
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent && resp.StatusCode != http.StatusNotModified {
		w.WriteHeader(resp.StatusCode); return
	}
	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	isPlaylist := strings.Contains(ct, "mpegurl") || strings.HasSuffix(strings.ToLower(target.Path), ".m3u8")
	if isPlaylist && req.Method == http.MethodGet {
		body, e := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
		if e != nil { http.Error(w, "playlist read failed", http.StatusBadGateway); return }
		base := target
		text := string(body)
		lines := strings.Split(text, "\n")
		for i, line := range lines {
			trim := strings.TrimSpace(line)
			if trim == "" { continue }
			if strings.HasPrefix(trim, "#") {
				lines[i] = uriAttr.ReplaceAllStringFunc(line, func(match string) string {
					sub := uriAttr.FindStringSubmatch(match); if len(sub) != 2 { return match }
					ref, e := target.Parse(sub[1]); if e != nil || r.validate(ref) != nil { return match }
					return `URI="` + r.proxyURL(ref.String()) + `"`
				})
				continue
			}
			ref, e := base.Parse(trim)
			if e == nil && r.validate(ref) == nil { lines[i] = strings.Replace(line, trim, r.proxyURL(ref.String()), 1) }
		}
		// Rewriting playlist URIs changes its byte length. Do not forward the
		// upstream Content-Length or clients may truncate the rewritten playlist.
		w.Header().Del("Content-Length")
		w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
		w.WriteHeader(resp.StatusCode); _, _ = io.WriteString(w, strings.Join(lines, "\n")); return
	}
	w.WriteHeader(resp.StatusCode)
	if req.Method != http.MethodHead { _, _ = io.Copy(w, resp.Body) }
}

