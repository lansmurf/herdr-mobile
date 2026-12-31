package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
)

func runInstall(ctx context.Context, home, nameOverride, tlsAddr, httpAddr string, withTailscale, withTunnel bool) error {
	binPath, err := os.Executable()
	if err != nil {
		return err
	}
	binPath, _ = filepath.EvalSymlinks(binPath)
	id, err := loadIdentity(home, nameOverride)
	if err != nil {
		return err
	}

	args := []string{binPath, "serve", "--listen", tlsAddr, "--http-listen", httpAddr}
	if nameOverride != "" {
		args = append(args, "--name", nameOverride)
	}
	if withTunnel {
		args = append(args, "--tunnel")
	}

	switch runtime.GOOS {
	case "darwin":
		plistPath := filepath.Join(home, "Library", "LaunchAgents", "dev.herdr.mobile-bridge.plist")
		logPath := filepath.Join(id.ConfigDir, "bridge.log")
		if err := os.MkdirAll(filepath.Dir(plistPath), 0755); err != nil {
			return err
		}
		var argXML strings.Builder
		for _, a := range args {
			fmt.Fprintf(&argXML, "    <string>%s</string>\n", a)
		}
		pathEnv := filepath.Join(home, ".local/bin") + ":/opt/homebrew/bin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
		plist := fmt.Sprintf(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>dev.herdr.mobile-bridge</string>
  <key>ProgramArguments</key>
  <array>
%s  </array>
  <key>EnvironmentVariables</key>
  <dict>
    <key>PATH</key><string>%s</string>
  </dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>%s</string>
  <key>StandardErrorPath</key><string>%s</string>
</dict>
</plist>
`, argXML.String(), pathEnv, logPath, logPath)
		if err := os.WriteFile(plistPath, []byte(plist), 0644); err != nil {
			return err
		}
		uid := fmt.Sprintf("gui/%d", os.Getuid())
		_ = exec.CommandContext(ctx, "launchctl", "bootout", uid, plistPath).Run()
		if out, err := exec.CommandContext(ctx, "launchctl", "bootstrap", uid, plistPath).CombinedOutput(); err != nil {
			return fmt.Errorf("launchctl bootstrap: %v (%s)", err, strings.TrimSpace(string(out)))
		}
		fmt.Printf("Installed macOS LaunchAgent: %s\n", plistPath)

	case "linux":
		unitPath := filepath.Join(home, ".config", "systemd", "user", "herdr-bridge.service")
		if err := os.MkdirAll(filepath.Dir(unitPath), 0755); err != nil {
			return err
		}
		unit := fmt.Sprintf(`[Unit]
Description=Herdr Mobile Bridge
After=network-online.target

[Service]
ExecStart=%s
Restart=always
RestartSec=2
Environment=PATH=%s/.local/bin:/usr/local/bin:/usr/bin:/bin

[Install]
WantedBy=default.target
`, strings.Join(args, " "), home)
		if err := os.WriteFile(unitPath, []byte(unit), 0644); err != nil {
			return err
		}
		if out, err := exec.CommandContext(ctx, "systemctl", "--user", "daemon-reload").CombinedOutput(); err != nil {
			return fmt.Errorf("systemctl daemon-reload: %v (%s)", err, strings.TrimSpace(string(out)))
		}
		if out, err := exec.CommandContext(ctx, "systemctl", "--user", "enable", "--now", "herdr-bridge.service").CombinedOutput(); err != nil {
			return fmt.Errorf("systemctl enable: %v (%s)", err, strings.TrimSpace(string(out)))
		}
		fmt.Printf("Installed systemd user service: %s\n", unitPath)

	default:
		return fmt.Errorf("install not supported on %s; run `herdr-bridge serve` directly", runtime.GOOS)
	}

	_, httpPort, _ := splitPort(httpAddr, "8445")
	if withTailscale {
		if tsBin, err := exec.LookPath("tailscale"); err == nil {
			if err := exec.CommandContext(ctx, tsBin, "serve", "--bg", "--https=8443", "http://127.0.0.1:"+httpPort).Run(); err == nil {
				fmt.Println("Configured Tailscale Serve on https://<your-host>.ts.net:8443")
			}
		}
	}

	_, tlsPort, _ := splitPort(tlsAddr, "8444")
	fmt.Println()
	return runPair(ctx, home, nameOverride, tlsPort, httpPort, nil)
}

func splitPort(addr, fallback string) (string, string, error) {
	if addr == "" {
		return "", fallback, nil
	}
	if i := strings.LastIndexByte(addr, ':'); i >= 0 && i+1 < len(addr) {
		return addr[:i], addr[i+1:], nil
	}
	return addr, fallback, nil
}
