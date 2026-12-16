# Unimplemented and unverified boundaries

This page is the single list of product boundaries that are not implemented or not verified. Other
layers link here instead of repeating them.

## VPN

- Merged dual-end VPN status and UI state is not implemented. The Primary's VPN surface is the only
  VPN surface.
- The real-device path for token replacement, daemon reconnect, descriptor lifetime and the two-end
  forwarder/core path is not verified. The decision logic is covered separately from the device
  path.

## Display

- The display density and trial target the main user from the managed Primary. The platform applies
  a forced density only while that target user is the foreground user, so the managed UI cannot show
  the main-user trial result before the user switches; that product boundary is inherent to the
  target choice.
- Changing and clearing the main-user display density through the managed Primary's App-supplied
  window service is not verified on a device. OEM permission, SELinux behavior, rollback and closing
  the display owners are not covered by JVM tests.

## Cross-user transport

- The cross-user provider and connection-owner path, `ConnectivityManager` and `/proc/net` process
  lookup, and the device path are not covered by JVM tests.

## Installation update

- An installation update that replaces both user installs and restarts the daemon is not verified on
  a device.

## Removal completion

- The after-reply removal of the main Companion and the bounded post-reply confirmation of
  managed-profile deletion are not verified on a device. That covers the time after the reply, the
  daemon's continued service or exit, and the cleanup of the main-user values.

## Profile deletion with a profile owner

- Managed-profile deletion while a profile owner is present is not verified on a device. Deletion is
  not gated by an owner in the product model.

## Automatic activation

- The main-user auto-activation mirror from the managed Primary's policy to the Companion's
  automatic path is not verified on a device, and the automatic activation through the vendor
  engineering-mode page is not covered by JVM tests.

## Install claims and catalogue cleanup

- `installClaims` are persisted App state but have no automatic settlement pass, and the daemon has
  no catalogue reconcile method. A claim or a stale catalogue row stays until an explicit App
  managed-app operation removes it; the App list keep set still includes unresolved claims.

The platform behavior behind these boundaries is in [07-hidden-api](../primitives/07-hidden-api.md),
[05-state](../primitives/05-state.md), [06-engineer-mode](../primitives/06-engineer-mode.md),
[10-bridge](../primitives/10-bridge.md) and [11-rewriter](../primitives/11-rewriter.md).
