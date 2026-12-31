package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"time"

	"github.com/quic-go/quic-go/http3"
)

func serveDual(ctx context.Context, tlsAddr, httpAddr string, cert tls.Certificate, handler http.Handler) error {
	errs := make(chan error, 3)

	// Advertise HTTP/3 QUIC on the TLS port so QUIC-capable clients upgrade automatically.
	altSvc := ""
	if _, port, err := net.SplitHostPort(tlsAddr); err == nil && port != "" {
		altSvc = fmt.Sprintf(`h3=":%s"; ma=86400`, port)
	}
	withAltSvc := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if altSvc != "" && r.TLS != nil {
			w.Header().Set("Alt-Svc", altSvc)
		}
		handler.ServeHTTP(w, r)
	})

	tlsCfg := &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
		NextProtos:   []string{"h2", "http/1.1"},
	}

	var closers []func()

	if tlsAddr != "" {
		tcpLn, err := net.Listen("tcp", tlsAddr)
		if err != nil {
			return fmt.Errorf("listen tcp %s: %w", tlsAddr, err)
		}
		httpsSrv := &http.Server{
			Handler:           withAltSvc,
			TLSConfig:         tlsCfg,
			ReadHeaderTimeout: 5 * time.Second,
			ReadTimeout:       30 * time.Second,
			IdleTimeout:       90 * time.Second,
			BaseContext:       func(net.Listener) context.Context { return ctx },
		}
		closers = append(closers, func() {
			shut, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			_ = httpsSrv.Shutdown(shut)
		})
		go func() {
			log.Printf("listening HTTPS (TLS 1.3 + HTTP/2) on https://%s", tcpLn.Addr())
			if err := httpsSrv.ServeTLS(tcpLn, "", ""); err != nil && !errors.Is(err, http.ErrServerClosed) {
				errs <- err
			}
		}()

		h3Srv := &http3.Server{
			Addr:      tlsAddr,
			Handler:   withAltSvc,
			TLSConfig: http3.ConfigureTLSConfig(tlsCfg.Clone()),
		}
		udpConn, err := net.ListenPacket("udp", tlsAddr)
		if err != nil {
			log.Printf("QUIC/HTTP3 UDP bind on %s unavailable (%v); continuing with HTTPS/TCP", tlsAddr, err)
		} else {
			closers = append(closers, func() { _ = h3Srv.Close(); _ = udpConn.Close() })
			go func() {
				log.Printf("listening HTTP/3 (direct QUIC) on udp://%s", udpConn.LocalAddr())
				if err := h3Srv.Serve(udpConn); err != nil && ctx.Err() == nil && !errors.Is(err, http.ErrServerClosed) {
					errs <- err
				}
			}()
		}
	}

	if httpAddr != "" {
		ln, err := net.Listen("tcp", httpAddr)
		if err != nil {
			for _, c := range closers {
				c()
			}
			return fmt.Errorf("listen http %s: %w", httpAddr, err)
		}
		httpSrv := &http.Server{
			Handler:           handler,
			ReadHeaderTimeout: 5 * time.Second,
			ReadTimeout:       30 * time.Second,
			IdleTimeout:       90 * time.Second,
			BaseContext:       func(net.Listener) context.Context { return ctx },
		}
		closers = append(closers, func() {
			shut, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			_ = httpSrv.Shutdown(shut)
		})
		go func() {
			log.Printf("listening HTTP (loopback/proxy) on http://%s", ln.Addr())
			if err := httpSrv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
				errs <- err
			}
		}()
	}

	select {
	case <-ctx.Done():
		for _, c := range closers {
			c()
		}
		return nil
	case err := <-errs:
		for _, c := range closers {
			c()
		}
		return err
	}
}

var tryCloudflareRE = regexp.MustCompile(`https://[a-z0-9-]+\.trycloudflare\.com`)

// startCloudflared launches a zero-account Cloudflare QUIC quick tunnel to httpAddr
// and writes the live HTTPS URL to <configDir>/tunnel-url so `herdr-bridge pair` picks it up.
func startCloudflared(ctx context.Context, httpAddr, cfgDir string) {
	bin, err := exec.LookPath("cloudflared")
	if err != nil {
		log.Printf("--tunnel requested but cloudflared not found on PATH: %v", err)
		return
	}
	target := "http://" + httpAddr
	urlFile := filepath.Join(cfgDir, "tunnel-url")
	defer os.Remove(urlFile)

	for ctx.Err() == nil {
		cmd := exec.CommandContext(ctx, bin, "tunnel", "--no-autoupdate", "--protocol", "quic", "--url", target)
		stderr, err := cmd.StderrPipe()
		if err != nil {
			log.Printf("cloudflared pipe: %v", err)
			return
		}
		if err := cmd.Start(); err != nil {
			log.Printf("cloudflared start: %v", err)
			return
		}
		sc := bufio.NewScanner(stderr)
		for sc.Scan() {
			line := sc.Text()
			if m := tryCloudflareRE.FindString(line); m != "" {
				_ = os.WriteFile(urlFile, []byte(m+"\n"), 0600)
				log.Printf("cloudflared QUIC tunnel ready: %s", m)
			}
		}
		_ = cmd.Wait()
		if ctx.Err() != nil {
			return
		}
		time.Sleep(3 * time.Second)
	}
}
