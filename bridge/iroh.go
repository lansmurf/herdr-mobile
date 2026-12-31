package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/tmc/go-iroh/dns"
	"github.com/tmc/go-iroh/iroh"
	"github.com/tmc/go-iroh/key"
	"github.com/tmc/go-iroh/netaddr"
	"github.com/tmc/go-iroh/relay"
)

const irohALPN = "herdr/1"

func startIroh(ctx context.Context, sk key.SecretKey, relayURL string, handler http.Handler) (func(), error) {
	mode := relay.ModeDefault()
	if raw := strings.TrimSpace(relayURL); raw != "" {
		u, err := netaddr.ParseRelayURL(raw)
		if err != nil {
			return nil, fmt.Errorf("iroh relay url %q: %w", raw, err)
		}
		mode = relay.ModeCustomURLs(u)
	}

	pub, err := iroh.N0PkarrPublisher(sk, nil)
	if err != nil {
		return nil, fmt.Errorf("iroh pkarr publisher: %w", err)
	}

	lookup := &iroh.AddressLookupServices{}
	lookup.AddPublisher(pub)
	lookup.AddResolver(iroh.N0DNSAddressLookup(nil))

	ep, err := iroh.Bind(ctx,
		iroh.WithSecretKey(sk),
		iroh.WithALPNs(irohALPN),
		iroh.WithRelayMode(mode),
		iroh.WithAddressLookup(lookup),
	)
	if err != nil {
		_ = pub.Close()
		return nil, fmt.Errorf("iroh bind: %w", err)
	}

	ln, err := ep.ListenStreams()
	if err != nil {
		_ = pub.Close()
		shutCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = ep.Shutdown(shutCtx)
		cancel()
		return nil, fmt.Errorf("iroh listen streams: %w", err)
	}

	pubCtx, pubCancel := context.WithCancel(ctx)
	publish := func(addr netaddr.EndpointAddr) {
		if addrs := addr.Addrs(); len(addrs) > 0 {
			lookup.Publish(dns.NewEndpointData(addrs...))
		}
	}
	go func() {
		for addr := range ep.WatchAddr().Stream(pubCtx) {
			publish(addr)
		}
	}()
	go func() {
		if err := ep.Online(pubCtx); err != nil {
			return
		}
		addr := ep.Addr()
		publish(addr)
		relays := addr.RelayURLs()
		relayStr := ""
		if len(relays) > 0 {
			relayStr = " · relay=" + relays[0].String()
		}
		log.Printf("iroh online · iroh://%s%s", ep.ID().String(), relayStr)
	}()

	srv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       90 * time.Second,
		BaseContext:       func(net.Listener) context.Context { return ctx },
	}
	go func() {
		log.Printf("listening Iroh P2P QUIC (alpn=%s) on iroh://%s", irohALPN, ep.ID().String())
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) && !errors.Is(err, net.ErrClosed) {
			log.Printf("iroh http serve ended: %v", err)
		}
	}()

	return func() {
		pubCancel()
		shut, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv.Shutdown(shut)
		_ = ln.Close()
		_ = pub.Close()
		_ = ep.Shutdown(shut)
	}, nil
}
