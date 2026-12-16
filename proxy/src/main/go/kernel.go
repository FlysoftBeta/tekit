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

var (
	kernelMutex sync.Mutex
	// activeForwardTunFD is the descriptor configured into the companion-tun inbound, or -1.
	activeForwardTunFD = -1
)

func validate(homeDir, profile string) error {
	kernelMutex.Lock()
	defer kernelMutex.Unlock()

	previousHome := constant.Path.HomeDir()
	constant.SetHomeDir(homeDir)
	defer constant.SetHomeDir(previousHome)
	_, err := parseProfile(profile, coreOverrides{
		tunFD:         1,
		forwardTunFD:  -1,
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
	forwardFD := overrides.forwardTunFD
	activeTun := listener.GetTunConf()
	// A reload may pass the descriptor that the existing listener already owns.
	pendingFD := fd >= 0 && (!activeTun.Enable || activeTun.FileDescriptor != fd) && fd != activeForwardTunFD
	pendingForwardFD := forwardFD > 0 && forwardFD != fd &&
		forwardFD != activeForwardTunFD &&
		(!activeTun.Enable || activeTun.FileDescriptor != forwardFD)
	defer func() {
		if pendingFD {
			if err := unix.Close(fd); err != nil {
				log.Errorln("Close unused TUN descriptor: %v", err)
			}
		}
		if pendingForwardFD {
			if err := unix.Close(forwardFD); err != nil {
				log.Errorln("Close unused forward TUN descriptor: %v", err)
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
	if forwardFD > 0 {
		if _, err := unix.FcntlInt(uintptr(forwardFD), unix.F_GETFD, 0); err != nil {
			return fmt.Errorf("check forward TUN descriptor: %w", err)
		}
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

	// Mihomo owns both descriptors once ApplyConfig runs; a listener start failure after this
	// point is reported by mihomo and is not closed by this package.
	pendingFD = false
	pendingForwardFD = false
	activeForwardTunFD = -1
	if forwardFD > 0 {
		activeForwardTunFD = forwardFD
	}
	hub.ApplyConfig(cfg)
	if !listener.GetTunConf().Enable {
		shutdown()
		constant.SetHomeDir(previousHome)
		return errors.New("mihomo could not start the TUN listener")
	}
	return nil
}

func stop() {
	kernelMutex.Lock()
	defer kernelMutex.Unlock()

	if listener.GetTunConf().Enable || activeForwardTunFD > 0 {
		shutdown()
	}
}

func shutdown() {
	tunnel.OnSuspend()
	executor.Shutdown()
	// Cleanup closes the top-level TUN but leaves inbound listeners running.
	listener.PatchInboundListeners(map[string]constant.InboundListener{}, tunnel.Tunnel, true)
	// Cleanup closes the listener but retains LastTunConf, including its old descriptor.
	listener.ReCreateTun(listenerconfig.Tun{}, tunnel.Tunnel)
	route.ReCreateServer(&route.Config{})
	activeForwardTunFD = -1
}
