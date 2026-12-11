# Contributing

Thank you for helping improve DualInit + BankMode!

## Local Verification

Run the offline verification suite before opening a PR:

```bash
make check
```

To build the companion APK locally:

```bash
mkdir -p .envs/config && cp .env.example .envs/config/build.env
chmod 600 .envs/config/build.env
# Edit .envs/config/build.env with your AOSP prebuilts and Android build-tools paths
ALLOW_NEW_KEYSTORE=1 make build-app
```

## Rules

- Keep all user-facing docs plain, accurate, and reproducible.
- Never commit personal firmware hashes, signing keys, or local home paths.
- Keep `make check` green across both `boot-switcher/` and `app/`.
