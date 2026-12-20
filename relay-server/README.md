# VideoTogether HLS Relay (experimental)

This is a separate, token-protected HTTP relay for HLS playlists and media segments. It is not deployed by this repository and the Android app supports configuring it in-app.

## Required environment
- `RELAY_TOKEN`: at least 32 characters of random secret.
- `RELAY_ALLOWED_HOSTS`: comma-separated source hostnames, for example `cdn.example.com,media.example.net`. Only these exact domains and their subdomains are accepted.
- `RELAY_PUBLIC_URL`: public HTTPS origin of this service, with no trailing slash or path (used to rewrite playlist URLs).
- `ADDR`: optional listen address; defaults to `:8080`.

Build with Docker: `docker build -t vt-hls-relay .`.

## Request
Send `GET /proxy?url=<URL-encoded-source-url>` with `Authorization: Bearer <RELAY_TOKEN>`. The service rewrites HLS playlist segment and URI attributes to pass through itself, and forwards byte-range headers for media requests.

## Security / limitations
- This is an experimental single-process relay, not a production deployment.
- Configure a narrow source-host allowlist. Do not use wildcard or broad shared CDN domains unless you understand the implications.
- The service rejects private, loopback, link-local and non-global destination IPs and revalidates redirects.
- No source cookies, authorization headers, or Referer are forwarded. Some protected streaming sites will not work.
- A single shared bearer token is used; per-room authorization, quotas, rate limiting, audit controls, and TLS termination must be provided by the deployment environment before public use.
- HLS encryption key URI attributes are rewritten, but DRM, signed URLs that expire, complex URI attributes, and non-HLS manifests may require additional handling.
- The Android client stores the configured endpoint and bearer token encrypted with Android Keystore and routes media requests through the relay when enabled. The service still must be deployed and configured before use.
