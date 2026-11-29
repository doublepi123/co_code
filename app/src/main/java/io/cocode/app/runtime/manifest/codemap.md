# app/src/main/java/io/cocode/app/runtime/manifest/

## Responsibility

Parses and validates `assets/runtime-manifest.json`, the source of truth for Alpine rootfs pins, Cox's npm fallback package/version, supported ABI downloads and server port.

## Design

- `RuntimeManifest` contains schema/runtime/Alpine versions, Cox port, `T3Spec` and architecture map. JSON parsing ignores unknown fields, so older assets remain compatible.
- `T3Spec` accepts only the supported Cox npm package and a stable three-part fallback version.
- `RuntimeArchitecture` validates HTTPS archive URLs and lowercase SHA-256 values. Missing ABIs, invalid ports and unsupported Cox packages fail validation.
- Legacy `agents` entries in older runtime manifest assets are ignored; new manifests do not declare agents.
- `RuntimeManifestReader` has an injected asset reader and pure serialization/validation, with no Android APIs.
