package main

import (
	"errors"
	"fmt"
	"os"
	"sync"

	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
	listenerconfig "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"golang.org/x/sys/unix"
)

var kernelMutex sync.Mutex

func validate(homeDir, profile string) error {
	kernelMutex.Lock()
	defer kernelMutex.Unlock()

	previousHome := constant.Path.HomeDir()
	constant.SetHomeDir(homeDir)
	defer constant.SetHomeDir(previousHome)
	_, err := parseProfile(profile, coreOverrides{
		tunFD:         1,
		rewriterPort:  1,
		rewriterRules: []string{"DOMAIN,example.invalid"},
		controller:    "127.0.0.1:1",
		secret:        "validation",
		uiDir:         "ui",
	})
	return err
}

func start(homeDir, profile, overridesJSON string) error {
	kernelMutex.Lock()
	defer kernelMutex.Unlock()

	overrides, err := decodeOverrides(overridesJSON)
	fd := overrides.tunFD
	activeTun := listener.GetTunConf()
	// A reload may pass the descriptor that the existing listener already owns.
	pendingFD := fd >= 0 && (!activeTun.Enable || activeTun.FileDescriptor != fd)
	defer func() {
		if pendingFD {
			if err := unix.Close(fd); err != nil {
				log.Errorln("Close unused TUN descriptor: %v", err)
			}
		}
	}()
	if err != nil {
		return err
	}
	if fd <= 0 {
		return errors.New("TUN descriptor must be positive")
	}
	if _, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0); err != nil {
		return fmt.Errorf("check TUN descriptor: %w", err)
	}
	if err := os.MkdirAll(homeDir, 0o700); err != nil {
		return fmt.Errorf("create mihomo home: %w", err)
	}

	previousHome := constant.Path.HomeDir()
	constant.SetHomeDir(homeDir)
	cfg, err := parseProfile(profile, overrides)
	if err != nil {
		constant.SetHomeDir(previousHome)
		return err
	}

	closeTailscaleOutbounds()
	pendingFD = false
	hub.ApplyConfig(cfg)
	if !listener.GetTunConf().Enable {
		shutdown()
		constant.SetHomeDir(previousHome)
		return errors.New("mihomo could not start the TUN listener")
	}
	return nil
}

func hasActiveTun(fd int) bool {
	kernelMutex.Lock()
	defer kernelMutex.Unlock()

	active := listener.GetTunConf()
	if !active.Enable || active.FileDescriptor != fd {
		return false
	}
	_, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0)
	return err == nil
}

func stop() {
	kernelMutex.Lock()
	defer kernelMutex.Unlock()

	if listener.GetTunConf().Enable {
		shutdown()
	}
}

func shutdown() {
	tunnel.OnSuspend()
	closeTailscaleOutbounds()
	executor.Shutdown()
	// Cleanup closes the listener but retains LastTunConf, including its old descriptor.
	listener.ReCreateTun(listenerconfig.Tun{}, tunnel.Tunnel)
	route.ReCreateServer(&route.Config{})
}

func closeTailscaleOutbounds() {
	closed := make(map[constant.Proxy]bool)
	closeProxy := func(proxy constant.Proxy) {
		if proxy.Type() != constant.Tailscale || closed[proxy] {
			return
		}
		closed[proxy] = true
		if err := proxy.Close(); err != nil {
			log.Warnln("Close Tailscale proxy %s: %v", proxy.Name(), err)
		}
	}
	for _, proxy := range tunnel.Proxies() {
		closeProxy(proxy)
	}
	for _, provider := range tunnel.Providers() {
		for _, proxy := range provider.Proxies() {
			closeProxy(proxy)
		}
	}
}
