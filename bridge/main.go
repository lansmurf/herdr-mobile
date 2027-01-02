package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	ossignal "os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

type multiFlag []string

func (m *multiFlag) String() string { return strings.Join(*m, ",") }
func (m *multiFlag) Set(v string) error {
	*m = append(*m, v)
	return nil
}

func executable(name string, paths ...string) string {
	for _, path := range paths {
		if s, err := os.Stat(path); err == nil && !s.IsDir() {
			return path
		}
	}
	return name
}

func main() {
	ctx, stop := ossignal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	cmd := "serve"
	args := os.Args[1:]
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		cmd = args[0]
		args = args[1:]
	}

	home, err := os.UserHomeDir()
	if err != nil {
		log.Fatal(err)
	}

	var runErr error
	switch cmd {
	case "serve":
		runErr = cmdServe(ctx, home, args)
	case "pair":
		runErr = cmdPair(ctx, home, args)
	case "install":
		runErr = cmdInstall(ctx, home, args)
	case "status":
		runErr = cmdStatus(ctx, home, args)
	case "help", "-h", "--help":
		printUsage()
		return
	default:
		printUsage()
		log.Fatalf("unknown command: %s", cmd)
	}
	if runErr != nil {
		log.Fatal(runErr)
	}
}

func printUsage() {
	fmt.Println(`herdr-bridge - mobile bridge for Herdr (direct HTTP/3 QUIC + TLS + Tailscale)

Usage:
  herdr-bridge serve   [flags]   Start the bridge (default)
  herdr-bridge pair    [flags]   Print a scannable QR code & pairing link
  herdr-bridge install [flags]   Install as a background service (macOS/Linux) and print QR
  herdr-bridge status  [flags]   Show machine identity, cert pin, and detected endpoints

Common flags (serve):
  --listen :8444                 Direct TLS 1.3 (HTTP/2) + HTTP/3 (QUIC) address
  --http-listen 127.0.0.1:8445   Loopback HTTP address for Tailscale Serve / reverse proxy
  --name <host>                  Display name for this machine (default: hostname)
  --no-iroh                      Disable Iroh P2P QUIC transport
  --iroh-relay <url>             Optional custom Iroh relay URL
  --tunnel                       Start a zero-account Cloudflare QUIC tunnel (cloudflared)
  --no-auth                      Disable Bearer token auth (not recommended)
  --proxy-upstream <url>         Optional failover cache/proxy mode for another bridge
  --proxy-token <token>          Bearer token for --proxy-upstream`)
}

func cmdPair(ctx context.Context, home string, args []string) error {
	fs := flag.NewFlagSet("pair", flag.ExitOnError)
	name := fs.String("name", "", "override machine display name")
	tlsPort := fs.String("port", "8444", "direct TLS/QUIC port")
	httpPort := fs.String("http-port", "8445", "loopback HTTP port used by reverse proxies")
	var urls multiFlag
	fs.Var(&urls, "url", "extra reachable endpoint URL (repeatable)")
	_ = fs.Parse(args)
	return runPair(ctx, home, *name, *tlsPort, *httpPort, urls)
}

func cmdStatus(ctx context.Context, home string, args []string) error {
	fs := flag.NewFlagSet("status", flag.ExitOnError)
	name := fs.String("name", "", "override machine display name")
	tlsPort := fs.String("port", "8444", "direct TLS/QUIC port")
	httpPort := fs.String("http-port", "8445", "loopback HTTP port")
	_ = fs.Parse(args)
	return runStatus(ctx, home, *name, *tlsPort, *httpPort)
}

func cmdInstall(ctx context.Context, home string, args []string) error {
	fs := flag.NewFlagSet("install", flag.ExitOnError)
	name := fs.String("name", "", "override machine display name")
	tlsAddr := fs.String("listen", ":8444", "direct TLS/QUIC listen address")
	httpAddr := fs.String("http-listen", "127.0.0.1:8445", "loopback HTTP address")
	noTailscale := fs.Bool("no-tailscale", false, "skip automatic tailscale serve setup")
	tunnel := fs.Bool("tunnel", false, "enable zero-account Cloudflare QUIC quick tunnel")
	_ = fs.Parse(args)
	return runInstall(ctx, home, *name, *tlsAddr, *httpAddr, !*noTailscale, *tunnel)
}

func cmdServe(ctx context.Context, home string, args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	tlsAddr := fs.String("listen", first(os.Getenv("HERDR_TLS_LISTEN"), ":8444"), "direct TLS 1.3 + HTTP/3 QUIC listen address")
	httpAddr := fs.String("http-listen", first(os.Getenv("HERDR_HTTP_LISTEN"), "127.0.0.1:8445"), "loopback HTTP listen address")
	name := fs.String("name", "", "display name for this machine")
	noAuth := fs.Bool("no-auth", false, "disable Bearer token authentication")
	noIroh := fs.Bool("no-iroh", false, "disable Iroh P2P QUIC transport")
	irohRelay := fs.String("iroh-relay", strings.TrimSpace(os.Getenv("HERDR_IROH_RELAY")), "optional custom Iroh relay URL")
	tunnel := fs.Bool("tunnel", false, "auto-start cloudflared QUIC quick tunnel")
	proxyUpstream := fs.String("proxy-upstream", strings.TrimSpace(os.Getenv("HERDR_PROXY_UPSTREAM")), "upstream bridge URL for failover cache/proxy mode")
	proxyToken := fs.String("proxy-token", strings.TrimSpace(os.Getenv("HERDR_PROXY_TOKEN")), "Bearer token for upstream bridge")
	proxyPin := fs.String("proxy-pin", strings.TrimSpace(os.Getenv("HERDR_PROXY_PIN")), "optional cert SHA-256 pin for upstream bridge")
	_ = fs.Parse(args)

	id, err := loadIdentity(home, *name)
	if err != nil {
		return err
	}

	dataDir := first(os.Getenv("HERDR_DATA_DIR"), filepath.Join(home, ".local", "share", "herdr-mobile"))
	if err := os.MkdirAll(dataDir, 0700); err != nil {
		return err
	}

	dbPath := first(os.Getenv("CTX_BOARDS_DB"), filepath.Join(home, ".local", "state", "ctx", "boards.db"))
	db := openOptionalRO(dbPath)
	if db != nil {
		defer db.Close()
	}

	l := &local{
		db:     db,
		dbPath: dbPath,
		desk:   filepath.Join(dataDir, "desk-signals.jsonl"),
	}
	mux := http.NewServeMux()

	var irohEnabled bool
	if *proxyUpstream != "" {
		transport := http.DefaultTransport.(*http.Transport).Clone()
		transport.ResponseHeaderTimeout = 20 * time.Second
		transport.DialContext = (&net.Dialer{Timeout: 3 * time.Second, KeepAlive: 25 * time.Second}).DialContext
		if *proxyPin != "" {
			wantPin := strings.ToLower(strings.TrimSpace(*proxyPin))
			transport.TLSClientConfig = &tls.Config{
				MinVersion:         tls.VersionTLS13,
				InsecureSkipVerify: true,
				VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
					if len(rawCerts) == 0 {
						return errors.New("no peer certificate")
					}
					if hex.EncodeToString(sha256Sum(rawCerts[0])) != wantPin {
						return errors.New("upstream certificate pin mismatch")
					}
					return nil
				},
			}
		}
		client := &http.Client{
			Transport:     transport,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		}
		p := &proxyBridge{
			local:     l,
			id:        id,
			iroh:      &irohEnabled,
			upstream:  strings.TrimRight(*proxyUpstream, "/"),
			token:     *proxyToken,
			cacheFile: filepath.Join(dataDir, "spaces-cache.json"),
			client:    client,
		}
		p.api(mux)
		go l.watchLocal(ctx, &p.hub, false)
	} else {
		hc := executable("hc", filepath.Join(home, ".local/bin/hc"), "/opt/homebrew/bin/hc", "/usr/local/bin/hc")
		app := executable("herdr-app", filepath.Join(home, ".local/bin/herdr-app"), "/Applications/Herdr.app/Contents/MacOS/herdr-app")
		_, tlsPort, _ := net.SplitHostPort(*tlsAddr)
		m := &mac{
			local:   l,
			id:      id,
			iroh:    &irohEnabled,
			tlsPort: first(tlsPort, "8444"),
			home:    home,
			hc:      hc,
			app:     app,
			refresh: make(chan terminal, 32),
		}
		m.api(mux)
		go m.run(ctx)
		go l.watchLocal(ctx, &m.hub, false)
	}

	l.api(mux)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { fail(w, 404, "not found") })

	if *tunnel && *httpAddr != "" {
		go startCloudflared(ctx, *httpAddr, id.ConfigDir)
	}

	handler := bearerAuth(id.Token, !*noAuth, compressResponses(mux))

	if !*noIroh {
		closeIroh, err := startIroh(ctx, id.IrohKey, *irohRelay, handler)
		if err != nil {
			log.Printf("iroh disabled (%v); continuing with direct HTTPS/QUIC", err)
		} else {
			irohEnabled = true
			defer closeIroh()
		}
	}

	irohStatus := "disabled"
	if irohEnabled {
		irohStatus = id.IrohID[:16] + "..."
	}
	log.Printf("herdr-bridge ready · machine=%s (%s) · auth=%v · ctx=%v · pin=%s · iroh=%s",
		id.Name, id.MachineID, !*noAuth, db != nil, id.CertSHA256[:16]+"...", irohStatus)

	return serveDual(ctx, *tlsAddr, *httpAddr, id.TLSCert, handler)
}
