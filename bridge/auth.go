package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/tmc/go-iroh/key"
)

type identity struct {
	MachineID  string
	Name       string
	Token      string
	CertSHA256 string
	TLSCert    tls.Certificate
	IrohKey    key.SecretKey
	IrohID     string
	ConfigDir  string
}

func configDir(home string) string {
	if v := strings.TrimSpace(os.Getenv("HERDR_MOBILE_CONFIG")); v != "" {
		return v
	}
	return filepath.Join(home, ".config", "herdr-mobile")
}

func shortHost() string {
	h, err := os.Hostname()
	if err != nil || strings.TrimSpace(h) == "" {
		return "herdr-host"
	}
	h = strings.TrimSuffix(strings.TrimSpace(h), ".local")
	if i := strings.IndexByte(h, '.'); i > 0 {
		h = h[:i]
	}
	return h
}

func loadOrCreateSecret(path string, nBytes int) (string, error) {
	if raw, err := os.ReadFile(path); err == nil {
		if s := strings.TrimSpace(string(raw)); len(s) >= nBytes {
			return s, nil
		}
	}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return "", err
	}
	buf := make([]byte, nBytes)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	s := hex.EncodeToString(buf)
	if err := os.WriteFile(path, []byte(s+"\n"), 0600); err != nil {
		return "", err
	}
	return s, nil
}

func lanIPs() []net.IP {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var ips []net.IP
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		// Skip virtual tunnel interfaces when collecting direct LAN addresses.
		if strings.HasPrefix(iface.Name, "utun") || strings.HasPrefix(iface.Name, "tailscale") ||
			strings.HasPrefix(iface.Name, "docker") || strings.HasPrefix(iface.Name, "br-") ||
			strings.HasPrefix(iface.Name, "veth") {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			ip4 := ip.To4()
			if ip4 == nil || ip4.IsLoopback() || ip4.IsLinkLocalUnicast() {
				continue
			}
			// Skip CGNAT (100.64.0.0/10, used by Tailscale) for direct LAN list.
			if ip4[0] == 100 && ip4[1] >= 64 && ip4[1] <= 127 {
				continue
			}
			if !slices.ContainsFunc(ips, func(existing net.IP) bool { return existing.Equal(ip4) }) {
				ips = append(ips, ip4)
			}
		}
	}
	return ips
}

func loadOrCreateCert(dir, host string) (tls.Certificate, string, error) {
	certPath := filepath.Join(dir, "cert.pem")
	keyPath := filepath.Join(dir, "key.pem")

	if cert, err := tls.LoadX509KeyPair(certPath, keyPath); err == nil && len(cert.Certificate) > 0 {
		if parsed, err := x509.ParseCertificate(cert.Certificate[0]); err == nil {
			if _, isECDSA := parsed.PublicKey.(*ecdsa.PublicKey); isECDSA && time.Now().Add(30 * 24 * time.Hour).Before(parsed.NotAfter) {
				sum := sha256.Sum256(parsed.Raw)
				return cert, hex.EncodeToString(sum[:]), nil
			}
		}
	}

	if err := os.MkdirAll(dir, 0700); err != nil {
		return tls.Certificate{}, "", err
	}
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return tls.Certificate{}, "", err
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return tls.Certificate{}, "", err
	}

	ips := append([]net.IP{net.ParseIP("127.0.0.1"), net.ParseIP("::1")}, lanIPs()...)
	dnsNames := []string{"localhost", host, host + ".local"}
	tmpl := &x509.Certificate{
		SerialNumber:          serial,
		Subject:               pkix.Name{CommonName: "herdr-bridge-" + host},
		NotBefore:             time.Now().Add(-10 * time.Minute),
		NotAfter:              time.Now().Add(5 * 365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		DNSNames:              dnsNames,
		IPAddresses:           ips,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		return tls.Certificate{}, "", err
	}
	keyDER, err := x509.MarshalPKCS8PrivateKey(priv)
	if err != nil {
		return tls.Certificate{}, "", err
	}

	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER})
	if err := os.WriteFile(certPath, certPEM, 0644); err != nil {
		return tls.Certificate{}, "", err
	}
	if err := os.WriteFile(keyPath, keyPEM, 0600); err != nil {
		return tls.Certificate{}, "", err
	}
	cert, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return tls.Certificate{}, "", err
	}
	sum := sha256.Sum256(der)
	return cert, hex.EncodeToString(sum[:]), nil
}

func loadOrCreateIrohKey(path string) (key.SecretKey, error) {
	if raw, err := os.ReadFile(path); err == nil {
		if len(raw) == key.SeedSize {
			if sk, err := key.SecretKeyFromSlice(raw); err == nil {
				return sk, nil
			}
		}
		if s := strings.TrimSpace(string(raw)); s != "" {
			if sk, err := key.ParseSecretKey(s); err == nil {
				return sk, nil
			}
		}
	}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return key.SecretKey{}, err
	}
	sk, err := key.GenerateSecretKey()
	if err != nil {
		return key.SecretKey{}, err
	}
	b := sk.Bytes()
	if err := os.WriteFile(path, []byte(hex.EncodeToString(b[:])+"\n"), 0600); err != nil {
		return key.SecretKey{}, err
	}
	return sk, nil
}

func loadIdentity(home, nameOverride string) (*identity, error) {
	dir := configDir(home)
	machineID, err := loadOrCreateSecret(filepath.Join(dir, "machine-id"), 8)
	if err != nil {
		return nil, fmt.Errorf("machine-id: %w", err)
	}
	token, err := loadOrCreateSecret(filepath.Join(dir, "token"), 32)
	if err != nil {
		return nil, fmt.Errorf("token: %w", err)
	}
	name := first(strings.TrimSpace(nameOverride), strings.TrimSpace(os.Getenv("HERDR_MACHINE_NAME")), shortHost())
	cert, pin, err := loadOrCreateCert(dir, name)
	if err != nil {
		return nil, fmt.Errorf("tls cert: %w", err)
	}
	irohKey, err := loadOrCreateIrohKey(filepath.Join(dir, "iroh.key"))
	if err != nil {
		return nil, fmt.Errorf("iroh key: %w", err)
	}
	return &identity{
		MachineID:  machineID,
		Name:       name,
		Token:      token,
		CertSHA256: pin,
		TLSCert:    cert,
		IrohKey:    irohKey,
		IrohID:     irohKey.Public().EndpointID().String(),
		ConfigDir:  dir,
	}, nil
}

func bearerAuth(token string, require bool, next http.Handler) http.Handler {
	if !require || token == "" {
		return next
	}
	want := []byte(token)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		auth := strings.TrimSpace(r.Header.Get("Authorization"))
		got, ok := strings.CutPrefix(auth, "Bearer ")
		if !ok || subtle.ConstantTimeCompare([]byte(strings.TrimSpace(got)), want) != 1 {
			w.Header().Set("WWW-Authenticate", `Bearer realm="herdr-bridge"`)
			fail(w, 401, "unauthorized")
			return
		}
		next.ServeHTTP(w, r)
	})
}
