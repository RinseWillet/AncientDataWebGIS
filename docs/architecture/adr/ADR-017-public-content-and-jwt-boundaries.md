# ADR-017: Public Content and JWT Boundaries

- **Status:** Proposed
- **Date:** 2026-12-29
- **Decision makers:** AncientData WebGIS maintainers

## Context

The security review found that media visibility was enforced in listings but not on file URLs, the raster proxy forwarded more than the public map needed, and bibliography URLs could render as unsafe links. The JWT library also has an open advisory and no patched release at the time of this decision.

## Decision

- Replace JJWT with Spring Security's Nimbus-backed JWT encoder and decoder. Retain the HS256 algorithm, UTF-8 secret handling, and token claims for existing sessions.
- Replace the file-serving rule in [ADR-001](./ADR-001-media-storage-strategy.md): public file URLs serve approved assets only. Administrators preview unpublished images through bearer-authenticated `GET /api/media/admin/{id}/file`. Both routes send `Cache-Control: no-store`.
- Replace the public proxy rule in [ADR-012](./ADR-012-raster-publishing-pipeline.md): allow WMS `GetMap` for a single registered catalog layer with an explicit set of tile parameters. GeoServer's administrative port stays on the trusted network.
- Validate new bibliography URLs on the backend, and render legacy values as links only when they use HTTP or HTTPS.

## Alternatives Considered

- Patching JJWT in place would leave the unpatched dependency in the application.
- Shortening media cache lifetimes or extending the GeoServer denylist would still leave gaps in public access control.

## Consequences

- Purge any previously cached media responses on rollout. Previously downloaded files cannot be revoked.
- Back up the GeoServer data directory and verify a catalog tile against the upgraded image in staging before upgrading production. Use direct trusted-network GeoServer access for capabilities and other non-public operations.
- Revisit the proxy allowlist if the public client needs a new service or map parameter.

## Implementation References

- [Raster publishing runbook](../../features/E3.1-raster-publishing-pipeline.md)
- [Compose deployment](../../../docker-compose.yml)
