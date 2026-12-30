# Security Policy

FlameTV is a home-LAN Android TV/phone streaming app with companion Python
servers. We take reports that affect user credentials, local files, the
library server, or the update path seriously.

## Supported versions

Only the latest published release and the current `main` branch receive
security fixes. FlameTV ships as a rolling APK, so please upgrade to the
latest version before reporting an issue.

| Version | Supported |
| --- | --- |
| Latest release / `main` | Yes |
| Older releases | No |

## Reporting a vulnerability

**Do not open a public GitHub issue for security vulnerabilities.**

Use GitHub's private vulnerability reporting:

https://github.com/michaelyessian8-web/flametv/security/advisories/new

Please include:

- FlameTV version name and version code (for example `1.7.74` / `242`) and
  whether it was a phone or Android TV install.
- Which component is affected: the Android app, built-in server (`:8100`),
  Termux server (`:8000`), Docker image, update checker, or a script under
  `server-tools/`.
- Clear reproduction steps and the security impact.
- Any relevant logs or proof-of-concept details, with secrets, API keys,
  tokens, passwords, and personal paths redacted.

We aim to acknowledge reports within a few days, triage them, and coordinate
a fix and disclosure with you. This is a volunteer project and has no bug
bounty program.

## In scope

Examples of vulnerabilities we want to hear about:

- Authentication bypass, authorization mistakes, or credential leakage in
  the built-in server (`EmbeddedHttpServer` / port `8100`) or the Termux
  server (`serve_library.py` / port `8000`).
- Path traversal or reading files outside the configured library roots,
  including symlink and same-prefix sibling-path tricks.
- Exposure of dot-prefixed paths such as `.requests/`, `.incoming/`, the
  download queue, passwords, or TorBox/TMDB keys through listings, APIs,
  logs, or proxies.
- Binding services to `0.0.0.0`, a public interface, or otherwise exposing
  the library to the internet.
- Sending credentials over plain HTTP to public/non-private hosts, disabling
  TLS verification, or bypassing `PrivateHosts` checks.
- Forging, tampering with, or bypassing APK update verification (HTTPS host
  checks, size limits, SHA-256 digest checks, or installer handoff).
- Command injection, unsafe archive/file handling, or arbitrary file writes
  in the server tools and maintenance scripts.
- Android-specific issues such as exported components, insecure backups,
  insecure network security configuration, or local file disclosure.
- Denial-of-service bugs that are remote, low-cost, and avoidable (for
  example unbounded headers, connections, or request bodies).

## Out of scope

- The documented plain-HTTP LAN streaming design. Traffic and Basic auth can
  be observed by someone already on an untrusted shared Wi-Fi; use a trusted
  home network or set the Advanced password.
- Attacks that require a rooted device, a user-installed CA certificate, a
  compromised OS/browser, or physical access to an unlocked device.
- Vulnerabilities in third-party services or apps (TorBox, TMDB, GitHub,
  Transmission, VLC/LibVLC, Android itself) unless FlameTV's integration
  makes the issue worse.
- Reports about the legality or availability of media a user chooses to
  stream. FlameTV does not provide content, indexers, or torrent sources.
- Missing hardening headers or best-practice suggestions with no concrete
  security impact.

## Security model and operator expectations

The project's security invariants are documented in `README.md` and
`AGENTS.md`. In short:

- Servers bind loopback and specific private interfaces only. **Never**
  expose port `8000` or `8100` to the internet or port-forward them.
- The library servers must reject traversal and dot-prefixed paths.
- Credentials are sent only over HTTPS or to loopback/private hosts.
- APK updates must come from GitHub over HTTPS and pass digest verification
  before installation.
- Do not commit signing keystores, passwords, API keys, or `.env` files.
  Report leaked secrets privately so they can be rotated.

Thank you for helping keep FlameTV and its users safe.
