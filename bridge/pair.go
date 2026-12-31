package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"

	qrcode "github.com/skip2/go-qrcode"
)

func detectTailscaleHTTPS(ctx context.Context, httpPort string) string {
	bin, err := exec.LookPath("tailscale")
	if err != nil {
		return ""
	}
	// Check tailscale serve status first to see if an HTTPS port is configured.
	servePort := ""
	if out, err := command(ctx, 3, bin, "serve", "status", "--json"); err == nil {
		var status struct {
			Web map[string]struct {
				Handlers map[string]struct {
					Proxy string `json:"Proxy"`
				} `json:"Handlers"`
			} `json:"Web"`
		}
		if json.Unmarshal(out, &status) == nil {
			for hostPort, web := range status.Web {
				for _, h := range web.Handlers {
					if strings.Contains(h.Proxy, ":"+httpPort) || strings.Contains(h.Proxy, ":8444") || strings.Contains(h.Proxy, ":8445") {
						return "https://" + hostPort
					}
				}
				if servePort == "" {
					servePort = hostPort
				}
			}
		}
	}
	// Fall back to Tailscale DNSName on direct TLS/QUIC port if Tailscale is connected.
	if out, err := command(ctx, 3, bin, "status", "--json"); err == nil {
		var st struct {
			BackendState string `json:"BackendState"`
			Self         struct {
				DNSName string `json:"DNSName"`
			} `json:"Self"`
		}
		if json.Unmarshal(out, &st) == nil && st.BackendState == "Running" {
			dns := strings.TrimSuffix(strings.TrimSpace(st.Self.DNSName), ".")
			if dns != "" {
				return "https://" + dns + ":8444"
			}
		}
	}
	return ""
}

func discoverEndpoints(ctx context.Context, id *identity, tlsPort, httpPort string, extras []string) []string {
	var endpoints []string
	add := func(raw string) {
		raw = strings.TrimRight(strings.TrimSpace(raw), "/")
		if raw == "" {
			return
		}
		if !slices.Contains(endpoints, raw) {
			endpoints = append(endpoints, raw)
		}
	}
	for _, e := range extras {
		add(e)
	}
	// 1. Direct LAN endpoints (HTTP/3 QUIC + TLS 1.3 with pinned cert SHA-256).
	for _, ip := range lanIPs() {
		add("https://" + net.JoinHostPort(ip.String(), tlsPort))
	}
	// 2. Zero-Tailscale Iroh P2P QUIC endpoint.
	if id.IrohID != "" {
		add("iroh://" + id.IrohID)
	}
	// 3. Tailscale HTTPS endpoint (if Tailscale is installed & running).
	if ts := detectTailscaleHTTPS(ctx, httpPort); ts != "" {
		add(ts)
	}
	// 4. Active Cloudflare QUIC quick tunnel (if `herdr-bridge serve --tunnel` is running).
	if raw, err := os.ReadFile(filepath.Join(id.ConfigDir, "tunnel-url")); err == nil {
		add(string(raw))
	}
	return endpoints
}

func buildPairingURI(id *identity, endpoints []string) string {
	q := url.Values{}
	q.Set("v", "1")
	q.Set("id", id.MachineID)
	q.Set("name", id.Name)
	q.Set("t", id.Token)
	if id.CertSHA256 != "" {
		q.Set("p", id.CertSHA256)
	}
	for _, ep := range endpoints {
		q.Add("u", ep)
	}
	return "herdr://pair?" + q.Encode()
}

func runPair(ctx context.Context, home, nameOverride, tlsPort, httpPort string, extras []string) error {
	id, err := loadIdentity(home, nameOverride)
	if err != nil {
		return err
	}
	endpoints := discoverEndpoints(ctx, id, tlsPort, httpPort, extras)
	if len(endpoints) == 0 {
		return fmt.Errorf("no reachable endpoints found; pass --url https://<host>:<port>")
	}
	uri := buildPairingURI(id, endpoints)

	qr, err := qrcode.New(uri, qrcode.Medium)
	if err == nil {
		fmt.Println(qr.ToSmallString(false))
	}
	fmt.Printf("Machine:   %s (%s)\n", id.Name, id.MachineID)
	fmt.Printf("Cert pin:  %s\n", id.CertSHA256[:16]+"...")
	if id.IrohID != "" {
		fmt.Printf("Iroh ID:   %s\n", id.IrohID)
	}
	fmt.Println("Endpoints:")
	for i, ep := range endpoints {
		fmt.Printf("  %d. %s\n", i+1, ep)
	}
	fmt.Println("\nPairing link (paste in Herdr app if not scanning QR):")
	fmt.Println(uri)
	return nil
}

func runStatus(ctx context.Context, home, nameOverride, tlsPort, httpPort string) error {
	id, err := loadIdentity(home, nameOverride)
	if err != nil {
		return err
	}
	endpoints := discoverEndpoints(ctx, id, tlsPort, httpPort, nil)
	ctxDB := first(os.Getenv("CTX_BOARDS_DB"), filepath.Join(home, ".local/state/ctx/boards.db"))
	_, ctxErr := os.Stat(ctxDB)
	fmt.Printf("Machine:   %s (%s)\n", id.Name, id.MachineID)
	fmt.Printf("Config:    %s\n", id.ConfigDir)
	fmt.Printf("Cert pin:  %s\n", id.CertSHA256)
	fmt.Printf("Iroh ID:   %s\n", id.IrohID)
	fmt.Printf("ctx DB:    %v\n", ctxErr == nil)
	fmt.Printf("Endpoints: %s\n", strings.Join(endpoints, ", "))
	return nil
}
