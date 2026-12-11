# Security Policy

## Supported Versions

Only the latest commit on the default branch is supported.

## Reporting a Vulnerability

Please report security issues privately through GitHub Security Advisories instead of opening a public issue.

## Safety & Scope Notice

- Flashing `init_boot` or writing block devices can render a device unbootable if mismatched firmware images or slots are used. Always keep a verified stock `init_boot.img` backup and confirm `fastboot` access before flashing.
- Never commit signing keystores (`*.jks`), device serials, or personal firmware dumps to this repository.
