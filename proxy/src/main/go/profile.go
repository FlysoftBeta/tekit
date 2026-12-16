package main

import (
	"encoding/json/v2"
	"errors"
	"fmt"
	"net/netip"
	"strings"

	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub/executor"
)

const rewriterProxy = "tekit-rewriter"

const companionTunName = "companion-tun"

type coreOverrides struct {
	tunFD         int
	forwardTunFD  int
	rewriterPort  int
	rewriterRules []string
	controller    string
	secret        string
	uiDir         string
	findProcess   bool
}

func decodeOverrides(data string) (coreOverrides, error) {
	var fields struct {
		TunFD         *int     `json:"tunFd"`
		ForwardTunFD  *int     `json:"forwardTunFd"`
		RewriterPort  *int     `json:"rewriterPort"`
		RewriterRules []string `json:"rewriterRules"`
		Controller    *string  `json:"controller"`
		Secret        *string  `json:"secret"`
		UIDir         *string  `json:"uiDir"`
		FindProcess   *bool    `json:"findProcess"`
	}
	overrides := coreOverrides{tunFD: -1, forwardTunFD: -1}
	err := json.Unmarshal([]byte(data), &fields, json.RejectUnknownMembers(true))
	if fields.TunFD != nil {
		overrides.tunFD = *fields.TunFD
	}
	if fields.ForwardTunFD != nil {
		overrides.forwardTunFD = *fields.ForwardTunFD
	}
	if err != nil {
		return overrides, fmt.Errorf("invalid core overrides: %w", err)
	}
	if fields.ForwardTunFD != nil && *fields.ForwardTunFD <= 0 {
		return overrides, errors.New("forward TUN descriptor must be positive")
	}
	if fields.TunFD == nil || fields.RewriterPort == nil || fields.RewriterRules == nil ||
		fields.Controller == nil || fields.Secret == nil || fields.UIDir == nil || fields.FindProcess == nil {
		return overrides, errors.New("core overrides must contain all fields with non-null values")
	}
	overrides.rewriterPort = *fields.RewriterPort
	overrides.rewriterRules = fields.RewriterRules
	overrides.controller = *fields.Controller
	overrides.secret = *fields.Secret
	overrides.uiDir = *fields.UIDir
	overrides.findProcess = *fields.FindProcess
	return overrides, nil
}

func parseProfile(profile string, overrides coreOverrides) (*config.Config, error) {
	merged, err := mergeProfile(profile, overrides)
	if err != nil {
		return nil, err
	}
	cfg, err := executor.ParseWithBytes(merged)
	if err != nil {
		return nil, err
	}

	// Mihomo derives the TUN prefixes from DNS and IPv6 settings unless the app supplies them.
	// Keep the listener settings tied to the already configured VpnService interface.
	cfg.General.Tun.Inet4Address = []netip.Prefix{netip.MustParsePrefix("172.19.0.1/30")}
	cfg.General.Tun.Inet6Address = []netip.Prefix{netip.MustParsePrefix("fdfe:dcba:9876::1/126")}
	return cfg, nil
}

func mergeProfile(profile string, overrides coreOverrides) ([]byte, error) {
	var settings map[string]any
	if err := yaml.Unmarshal([]byte(profile), &settings); err != nil {
		return nil, err
	}
	if settings == nil {
		settings = make(map[string]any)
	}
	for _, key := range []string{
		"tun", "port", "socks-port", "mixed-port", "redir-port", "tproxy-port",
		"listeners", "secret", "interface-name", "routing-mark",
	} {
		delete(settings, key)
	}
	for key := range settings {
		if strings.HasPrefix(key, "external-controller") || strings.HasPrefix(key, "external-ui") {
			delete(settings, key)
		}
	}

	settings["tun"] = map[string]any{
		"enable":                true,
		"stack":                 "gvisor",
		"file-descriptor":       overrides.tunFD,
		"mtu":                   9000,
		"auto-route":            false,
		"auto-detect-interface": false,
		"dns-hijack":            []string{"any:53"},
	}
	if overrides.forwardTunFD > 0 {
		settings["listeners"] = []any{
			map[string]any{
				"name":                  companionTunName,
				"type":                  "tun",
				"file-descriptor":       overrides.forwardTunFD,
				"stack":                 "gvisor",
				"mtu":                   9000,
				"inet4-address":         []string{"172.19.0.1/30"},
				"inet6-address":         []string{"fdfe:dcba:9876::1/126"},
				"dns-hijack":            []string{"any:53"},
				"auto-route":            false,
				"auto-detect-interface": false,
			},
		}
	}
	settings["sniffer"] = map[string]any{
		"enable": true,
		"sniff": map[string]any{
			"TLS":  map[string]any{"ports": []string{"1-65535"}},
			"HTTP": map[string]any{"ports": []string{"1-65535"}},
		},
	}
	if !overrides.findProcess {
		settings["find-process-mode"] = "off"
	}
	settings["external-controller"] = overrides.controller
	settings["secret"] = overrides.secret
	settings["external-ui"] = overrides.uiDir
	if _, present := settings["dns"]; !present {
		settings["dns"] = map[string]any{"enable": true, "enhanced-mode": "fake-ip"}
	}

	proxies, err := profileSequence(settings, "proxies")
	if err != nil {
		return nil, err
	}
	settings["proxies"] = append(proxies, map[string]any{
		"name":   rewriterProxy,
		"type":   "http",
		"server": "127.0.0.1",
		"port":   overrides.rewriterPort,
	})

	profileRules, err := profileSequence(settings, "rules")
	if err != nil {
		return nil, err
	}
	rules := make([]any, 0, len(overrides.rewriterRules)+len(profileRules)+1)
	for _, rule := range overrides.rewriterRules {
		rules = append(rules, rule+","+rewriterProxy)
	}
	if len(profileRules) == 0 {
		profileRules = []any{"MATCH,DIRECT"}
	}
	settings["rules"] = append(rules, profileRules...)
	return yaml.Marshal(settings)
}

func profileSequence(settings map[string]any, key string) ([]any, error) {
	if settings[key] == nil {
		return nil, nil
	}
	sequence, ok := settings[key].([]any)
	if !ok {
		return nil, fmt.Errorf("%s must be a YAML sequence", key)
	}
	return sequence, nil
}
