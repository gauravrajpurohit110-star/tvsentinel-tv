package tsnetbridge

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

// InterfaceProvider lets Android/Kotlin supply network interfaces via
// java.net.NetworkInterface, bypassing Android 11+ SELinux netlink_route_socket denial.
type InterfaceProvider interface {
	GetInterfacesJSON() string
}

type androidIfaceJSON struct {
	Index        int      `json:"index"`
	MTU          int      `json:"mtu"`
	Name         string   `json:"name"`
	HardwareAddr string   `json:"hwAddr"`
	Up           bool     `json:"up"`
	Loopback     bool     `json:"loopback"`
	Multicast    bool     `json:"multicast"`
	PointToPoint bool     `json:"pointToPoint"`
	Addrs        []string `json:"addrs"`
}

type StatusSnapshot struct {
	Running      bool     `json:"running"`
	BackendState string   `json:"backendState"`
	AuthURL      string   `json:"authURL"`
	Hostname     string   `json:"hostname"`
	DNSName      string   `json:"dnsName"`
	TailscaleIPs []string `json:"tailscaleIPs"`
	ListenPort   int      `json:"listenPort"`
	RelayPort    int      `json:"relayPort"`
	LastError    string   `json:"lastError"`
	LastLog      string   `json:"lastLog"`
}

var (
	mu           sync.Mutex
	ifaceProv    InterfaceProvider
	ifaceRegOnce sync.Once
	server       *tsnet.Server
	cancelRun    context.CancelFunc
	listeners    []net.Listener
	running      bool
	backendState = "Stopped"
	authURL      = ""
	hostnameVal  = ""
	dnsNameVal   = ""
	tsIPs        []string
	listenPortV  = 8765
	relayPortV   = 6466
	lastError    = ""
	lastLog      = "Idle"
)

// SetInterfaceProvider registers the Android Java NetworkInterface bridge for netmon.
// Call this once before Start() on Android 11+ devices.
func SetInterfaceProvider(p InterfaceProvider) {
	mu.Lock()
	ifaceProv = p
	mu.Unlock()

	ifaceRegOnce.Do(func() {
		netmon.RegisterInterfaceGetter(getAndroidInterfaces)
	})
}

func getAndroidInterfaces() ([]netmon.Interface, error) {
	mu.Lock()
	p := ifaceProv
	mu.Unlock()
	if p == nil {
		return nil, fmt.Errorf("android interface provider not registered")
	}

	raw := p.GetInterfacesJSON()
	if strings.TrimSpace(raw) == "" {
		return nil, fmt.Errorf("empty interface list from Android")
	}
	var items []androidIfaceJSON
	if err := json.Unmarshal([]byte(raw), &items); err != nil {
		return nil, fmt.Errorf("decode android interfaces: %w", err)
	}

	out := make([]netmon.Interface, 0, len(items))
	for _, it := range items {
		var flags net.Flags
		if it.Up {
			flags |= net.FlagUp
		}
		if it.Loopback {
			flags |= net.FlagLoopback
		}
		if it.Multicast {
			flags |= net.FlagMulticast
		}
		if it.PointToPoint {
			flags |= net.FlagPointToPoint
		}
		if !it.Loopback && !it.PointToPoint {
			flags |= net.FlagBroadcast
		}

		var hw net.HardwareAddr
		if it.HardwareAddr != "" {
			if parsed, err := net.ParseMAC(it.HardwareAddr); err == nil {
				hw = parsed
			}
		}

		addrs := make([]net.Addr, 0, len(it.Addrs))
		for _, cidr := range it.Addrs {
			ip, ipNet, err := net.ParseCIDR(cidr)
			if err != nil {
				continue
			}
			addrs = append(addrs, &net.IPNet{IP: ip, Mask: ipNet.Mask})
		}

		out = append(out, netmon.Interface{
			Interface: &net.Interface{
				Index:        it.Index,
				MTU:          it.MTU,
				Name:         it.Name,
				HardwareAddr: hw,
				Flags:        flags,
			},
			AltAddrs: addrs,
		})
	}
	return out, nil
}

func setLog(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	mu.Lock()
	lastLog = msg
	mu.Unlock()
}

// Start launches the embedded userspace Tailscale node and proxies tailnet traffic
// to the app's loopback-only HTTP/WebSocket server (and optional Android TV Remote v2 port).
func Start(
	stateDir string,
	hostname string,
	authKey string,
	localApiAddr string,
	remoteRelayAddr string,
	listenPort int,
	remoteRelayPort int,
) error {
	Stop()

	if stateDir == "" {
		return fmt.Errorf("stateDir is required")
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return fmt.Errorf("mkdir stateDir: %w", err)
	}
	// Ensure Go has a writable temp directory on Android.
	tmpDir := filepath.Join(stateDir, "tmp")
	_ = os.MkdirAll(tmpDir, 0o700)
	_ = os.Setenv("TMPDIR", tmpDir)
	_ = os.Setenv("HOME", stateDir)

	cleanHost := strings.TrimSpace(hostname)
	if cleanHost == "" {
		cleanHost = "living-room-tv"
	}
	if listenPort <= 0 {
		listenPort = 8765
	}

	ts := &tsnet.Server{
		Dir:      stateDir,
		Hostname: cleanHost,
		AuthKey:  strings.TrimSpace(authKey),
		Logf:     setLog,
	}

	ctx, cancel := context.WithCancel(context.Background())

	mu.Lock()
	server = ts
	cancelRun = cancel
	running = true
	backendState = "Starting"
	authURL = ""
	dnsNameVal = ""
	tsIPs = nil
	hostnameVal = cleanHost
	listenPortV = listenPort
	relayPortV = remoteRelayPort
	lastError = ""
	lastLog = "Starting embedded Tailscale…"
	mu.Unlock()

	if err := ts.Start(); err != nil {
		mu.Lock()
		lastError = err.Error()
		backendState = "Error"
		running = false
		mu.Unlock()
		cancel()
		_ = ts.Close()
		return err
	}

	go monitorStatus(ctx, ts)
	go startProxyListener(ctx, ts, fmt.Sprintf(":%d", listenPort), localApiAddr)

	if strings.TrimSpace(remoteRelayAddr) != "" && remoteRelayPort > 0 {
		go startProxyListener(ctx, ts, fmt.Sprintf(":%d", remoteRelayPort), strings.TrimSpace(remoteRelayAddr))
	}

	return nil
}

// Stop shuts down the embedded tsnet node and all tailnet listeners.
func Stop() {
	mu.Lock()
	cancel := cancelRun
	ts := server
	activeListeners := listeners
	cancelRun = nil
	server = nil
	listeners = nil
	running = false
	backendState = "Stopped"
	authURL = ""
	mu.Unlock()

	if cancel != nil {
		cancel()
	}
	for _, ln := range activeListeners {
		_ = ln.Close()
	}
	if ts != nil {
		_ = ts.Close()
	}
}

// ResetState stops Tailscale and wipes stored node credentials so a fresh login can occur.
func ResetState(stateDir string) {
	Stop()
	if stateDir != "" {
		_ = os.RemoveAll(stateDir)
	}
	mu.Lock()
	dnsNameVal = ""
	tsIPs = nil
	lastError = ""
	lastLog = "Tailscale state cleared"
	mu.Unlock()
}

// IsRunning returns whether the embedded node has been started.
func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return running
}

// GetStatusJSON returns the current tsnet state encoded as JSON for Kotlin/UI polling.
func GetStatusJSON() string {
	mu.Lock()
	ipsCopy := make([]string, len(tsIPs))
	copy(ipsCopy, tsIPs)
	snap := StatusSnapshot{
		Running:      running,
		BackendState: backendState,
		AuthURL:      authURL,
		Hostname:     hostnameVal,
		DNSName:      dnsNameVal,
		TailscaleIPs: ipsCopy,
		ListenPort:   listenPortV,
		RelayPort:    relayPortV,
		LastError:    lastError,
		LastLog:      lastLog,
	}
	mu.Unlock()

	b, err := json.Marshal(snap)
	if err != nil {
		return "{}"
	}
	return string(b)
}

func monitorStatus(ctx context.Context, ts *tsnet.Server) {
	lc, err := ts.LocalClient()
	if err != nil {
		mu.Lock()
		lastError = err.Error()
		mu.Unlock()
		return
	}

	// Poll faster during login/startup, then back off once Running to keep TV CPU idle.
	for {
		delay := 1500 * time.Millisecond
		st, err := lc.StatusWithoutPeers(ctx)
		if err == nil && st != nil {
			var ips []string
			for _, ip := range st.TailscaleIPs {
				ips = append(ips, ip.String())
			}
			dns := ""
			if st.Self != nil {
				dns = strings.TrimSuffix(st.Self.DNSName, ".")
			}

			mu.Lock()
			backendState = st.BackendState
			if st.AuthURL != "" {
				authURL = st.AuthURL
			} else if st.BackendState == "Running" {
				authURL = ""
				delay = 5 * time.Second
			}
			if dns != "" {
				dnsNameVal = dns
			}
			if len(ips) > 0 {
				tsIPs = ips
			}
			if st.BackendState == "Running" {
				lastError = ""
			}
			mu.Unlock()
		}

		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
	}
}

func startProxyListener(ctx context.Context, ts *tsnet.Server, listenAddr string, targetAddr string) {
	ln, err := ts.Listen("tcp", listenAddr)
	if err != nil {
		if ctx.Err() == nil {
			mu.Lock()
			lastError = fmt.Sprintf("listen %s: %v", listenAddr, err)
			mu.Unlock()
		}
		return
	}

	mu.Lock()
	if ctx.Err() != nil {
		mu.Unlock()
		_ = ln.Close()
		return
	}
	listeners = append(listeners, ln)
	mu.Unlock()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()

	for {
		clientConn, err := ln.Accept()
		if err != nil {
			select {
			case <-ctx.Done():
				return
			default:
				mu.Lock()
				lastError = fmt.Sprintf("accept %s: %v", listenAddr, err)
				mu.Unlock()
				time.Sleep(500 * time.Millisecond)
				continue
			}
		}

		go proxyConn(clientConn, targetAddr)
	}
}

func proxyConn(src net.Conn, targetAddr string) {
	defer src.Close()
	dst, err := net.DialTimeout("tcp", targetAddr, 5*time.Second)
	if err != nil {
		return
	}
	defer dst.Close()

	var wg sync.WaitGroup
	wg.Add(2)

	go func() {
		defer wg.Done()
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}()

	go func() {
		defer wg.Done()
		_, _ = io.Copy(src, dst)
		if cw, ok := src.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}()

	wg.Wait()
}
