# Security Policy

## Scope & Threat Model

`tv-proximity` is a personal, sideloaded Android TV utility designed for **trusted home Wi-Fi networks**:

- Face detection runs 100% on-device using Google ML Kit Face Detection.
- Firebase DataTransport background upload components are stripped in `AndroidManifest.xml`.
- The built-in diagnostics HTTP server (`port 8765`) restricts connections to RFC1918 private IPs, IPv6 ULA, and loopback (`403 Forbidden` otherwise), and has **no authentication within the same LAN**.
- Do **not** run the LAN dashboard on public, hotel, or untrusted shared networks.

## Reporting a Vulnerability

If you discover a security issue (for example, an unintended outbound transmission or a LAN-filter bypass), please open a private security advisory on GitHub or contact the maintainer directly rather than posting exploit details publicly.
