package main

import (
	"errors"
	"testing"

	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/listener"
)

func TestCompanionTunListenerStartup(t *testing.T) {
	patch := func(inbound *companionTunListener) {
		listeners := map[string]constant.InboundListener{}
		if inbound != nil {
			listeners[companionTunName] = inbound
		}
		listener.PatchInboundListeners(listeners, nil, true)
	}
	t.Cleanup(func() { patch(nil) })

	var active *companionTunListener
	first := &testTunInbound{fd: 10}
	active = active.forConfig(first, 10)
	if active.startError() == nil {
		t.Fatal("listener reported ready before Listen")
	}
	patch(active)
	if err := active.startError(); err != nil {
		t.Fatalf("listener reported failure after Listen succeeded: %v", err)
	}

	reload := active.forConfig(&testTunInbound{fd: 10}, 10)
	patch(reload)
	if reload != active || reload.startError() != nil || first.listenCalls != 1 {
		t.Fatal("reloading the same listener did not preserve its successful start")
	}

	listenErr := errors.New("failed to open the second TUN")
	failed := active.forConfig(&testTunInbound{fd: 11, listenErr: listenErr}, 11)
	patch(failed)
	if err := failed.startError(); !errors.Is(err, listenErr) {
		t.Fatalf("listener did not report the Listen failure: %v", err)
	}
	if !failed.listenAttempted {
		t.Fatal("failed listener did not record the descriptor handoff")
	}

	patch(nil)
	if first.closeCalls != 1 {
		t.Fatalf("replaced listener was closed %d times", first.closeCalls)
	}
}

type testTunInbound struct {
	constant.InboundListener
	fd          testTunConfig
	listenErr   error
	listenCalls int
	closeCalls  int
}

func (l *testTunInbound) Config() constant.InboundConfig { return l.fd }

func (l *testTunInbound) Listen(constant.Tunnel) error {
	l.listenCalls++
	return l.listenErr
}

func (l *testTunInbound) Close() error {
	l.closeCalls++
	return nil
}

type testTunConfig int

func (c testTunConfig) Name() string                          { return companionTunName }
func (c testTunConfig) Equal(cfg constant.InboundConfig) bool { return c == cfg }
