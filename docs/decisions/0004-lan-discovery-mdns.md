# ADR-0004: LAN discovery via mDNS (`mdns-sd`), behind feature `lan-discovery`

- **Status:** Accepted
- **Date:** 2026-12-10
- **Scope:** `essencia-transport` production endpoint binding for direct
  LAN sync (ADR-0003 §1). Replaces the test-only `MemoryLookup` +
  manual `advertise()` wiring when LAN discovery is enabled.

## Context

ADR-0003 makes direct P2P on a LAN the default, zero-third-party path,
discovered via mDNS/direct addresses from pairing. The shipped iroh code
binds `presets::Minimal` with an in-process `MemoryLookup` (ADR-0002),
which proves session logic in tests but cannot find a real peer: iroh
1.6 core ships DNS/pkarr/memory address lookup but **no mDNS module**.

Constraints: any discovery dependency needs this ADR first (AGENTS rule
6); discovery must leak no payload data and no key material; a spoofed
announcement must be worthless (peer authentication already rests on the
conn's remote `EndpointId` vs `paired_devices`, ADR-0003 §1); mobile
battery rules forbid background chatter the user didn't start — the
caller controls the discovery lifetime (foreground session / app-open
desktop), we do not spawn permanent daemons.

## Decision

1. **Add `mdns-sd` (MIT OR Apache-2.0, GPL-3-compatible) as an optional
   dependency** of `essencia-transport`, under a new Cargo feature
   `lan-discovery = ["iroh", "dep:mdns-sd"]`. Default builds stay
   free of it; `iroh` alone remains available for relay-only bindings.
2. **Service type `_essencia-sync._tcp`**, instance name = device id.
   TXT carries only public addressing: `device` (16-hex), `node`
   (iroh `EndpointId`), `addrs` (comma-separated bound socket
   addresses). No labels that identify the user beyond the random
   device id the peer already knows from pairing, no payload data.
3. **`bind_endpoint_lan(&DeviceId)`** binds a `Minimal`-preset endpoint
   with our own `MemoryLookup`, registers the service with all bound
   socket addresses, and browses in a background task that feeds
   resolved `EndpointInfo` into that lookup. Dialing then works
   unchanged (`sync_now` by `EndpointId`); session logic is untouched.
4. **Lifetime is the caller's:** dropping `LanDiscovery` aborts the
   browse task and shuts the daemon down. Shells bind it for a sync
   session (mobile) or app lifetime (desktop) — never as a hidden
   always-on service on battery.
5. **Untrusted input discipline:** TXT is parsed defensively (strict
   device-id shape, `EndpointId` parse, socket-addr parses, caps on
   counts) and a spoofed record can at worst cause a dial to a wrong
   address, which then fails endpoint authentication before any batch
   is applied. Discovery is a hint, never authority.

## Consequences

- **Positive:** real same-Wi-Fi phone↔desktop pairing needs no server,
  no relay, no typed IP addresses; the existing session/auth code is
  reused verbatim; feature-gating keeps the dependency out of default
  and relay-only builds.
- **Negative / accepted:** one more dependency to track (notices +
  MSRV); mDNS doesn't cross subnets/VLANs (accepted: that's what the
  mailbox node and the relay opt-in are for); two endpoints on one host
  sharing UDP/5353 is environment-dependent in tests (mitigated by
  retry-until-resolved in the integration test and a pure TXT-parse
  unit test that needs no network).
- **Rejected:** waiting for upstream iroh mDNS (none exists in 1.6
  core); hand-rolling DNS-SD packets (error-prone, unaudited);
  SSDP/UPnP discovery (heavier, router-dependent queries, worse
  spoofing story); QR-only addresses (DHCP makes them stale within
  hours); default DNS/pkarr discovery (third-party infrastructure by
  default, contradicts ADR-0003's opt-in relay stance).

## Follow-ups

- Real phone↔desktop LAN test as the ADR-0003 §5 go/no-go gate; record
  the result against this ADR (same-host test is not sufficient proof).
- If `mdns-sd` proves troublesome on Android (multicast locks are the
  shell's job — `WifiManager.MulticastLock` held during the session),
  revisit before M2; the binding is behind one function either way.
