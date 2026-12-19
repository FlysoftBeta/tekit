package main

import (
	"fmt"
	"sync/atomic"

	"github.com/metacubex/mihomo/constant"
)

const companionTunName = "companion-tun"

// Mihomo's listener registry logs Listen errors without returning them from ApplyConfig.
type companionTunListener struct {
	constant.InboundListener
	fd              int
	listenAttempted bool
	listenErr       error
	listening       atomic.Bool
}

func (l *companionTunListener) forConfig(inbound constant.InboundListener, fd int) *companionTunListener {
	// The registry keeps the live listener when the configuration is equal.
	if l != nil && l.fd == fd && l.listening.Load() && l.Config().Equal(inbound.Config()) {
		return l
	}
	return &companionTunListener{InboundListener: inbound, fd: fd}
}

func (l *companionTunListener) Listen(tunnel constant.Tunnel) error {
	l.listenAttempted = true
	l.listenErr = l.InboundListener.Listen(tunnel)
	l.listening.Store(l.listenErr == nil)
	return l.listenErr
}

func (l *companionTunListener) Close() error {
	// A failed replacement can leave the closed listener in Mihomo's registry until cleanup.
	if l.listening.Swap(false) {
		return l.InboundListener.Close()
	}
	return nil
}

func (l *companionTunListener) startError() error {
	if l.listening.Load() {
		return nil
	}
	if l.listenErr != nil {
		return fmt.Errorf("mihomo could not start %s: %w", companionTunName, l.listenErr)
	}
	return fmt.Errorf("mihomo did not start %s", companionTunName)
}
