# Tomato Live — Dependency & Supply Chain Security Report

## 1. Scanner Availability & Honest Limitations

| Tool | Status | Notes |
|---|---|---|
| `gitleaks` (`8.30.1`) | **EXECUTED** | History scan (`2` commits): **0 findings**. Working-dir scan: **1 finding** (Git-ignored `.env:27`). |
| `docker scout` (`v1.21.0`) | **INSTALLED — LOGIN REQUIRED** | Exited with `Log in with your Docker ID or email address to use docker scout.` — not logged in automatically. |
| `BOOT-INF/lib/` bytecode scan (`DEDUCTION`) | **EXECUTED** | Scanned `spring*`, `swagger*`, `springdoc*`, `jackson*` (excl. `jsontype`), `hibernate*`, `lettuce*`, `flyway*`, `nimbus*`; **1 hit**: `jackson-annotations-2.21.jar:com/fasterxml/jackson/annotation/JsonTypeInfo$Id.class` (enum definition itself). |
| Targeted NVD/advisory web verification | **EXECUTED** | Checked key high-risk components below. |
| `trivy`, `grype`, `semgrep`, `osv-scanner`, `codeql`, `dependency-check`, `syft`, `cdxgen` | **NOT INSTALLED** | Unavailable in this local environment; no fabricated scan results reported. |
| `mvnw dependency:tree` (sandboxed) | **BLOCKED** | Sandbox denied write access to `C:\Users\omsar\.m2\repository\eu` when fetching `maven-dependency-plugin`. |
| CycloneDX SBOM generation | **NOT EXECUTED** | `syft`/`cdxgen` missing and `pom.xml` not modified to add new build plugins. |

## 2. Key Runtime Dependencies (`target/tomato-live-0.0.1-SNAPSHOT.jar`)

| Component | Resolved Version | Advisory Review | Reachability / Risk |
|---|---|---|---|
| `spring-boot` (parent BOM) | `4.2.1` | Patches CVE-2026-59463/59464/59465/59466 (Dec 2026 batch) | Current baseline; monitor for `4.2.2+` |
| `spring-core` / `spring-webmvc` | `7.1.1` | Aligned with Spring Boot `4.2.1` | No unpatched flaw confirmed in used paths |
| `spring-security-*` | `7.2.1` | Aligned with Spring Boot `4.2.1` (no LDAP server / encryption IVs used) | Low |
| `tomcat-embed-core` | `11.0.30` | Patches CVE-2026-116830 (HTTP/2 DoS) and CVE-2026-118436 (CGI Servlet) | Current patched release |
| `jackson-core` / `jackson-databind` | **`3.1.9`** | **CVE-2026-150521** (CVE.org verified, CVSS v3.1 `5.6` Medium, CWE-502; `3.0.0..3.1.9`, fixed `3.1.10` Dec 13, 2026) | Bytecode scan (`DEDUCTION_HITS=1`: enum definition only) + `src/main` audit (`OrderResponse` record + `JsonNode` only) show no current `Id.DEDUCTION` exposure. Upgrade to `3.1.10+` via next Spring Boot `4.2.x` patch rather than unverified manual override. |
| `netty-*` | `4.2.22.Final` | Cumulative security release addressing prior 4.2.x codec/HTTP/2/HTTP/3 flaws | Current patched release |
| `postgresql` (JDBC) | `42.7.15` | Patches CVE-2026-134841/134842/134843 | Current patched release |
| `nimbus-jose-jwt` | `10.9.1` | Used exclusively for pinned HS256 JWT signing/verification | No known flaw flagged |
| `flyway-core` / `flyway-database-postgresql` | `12.11.0` | Startup migrations only; `clean-disabled: true` | Low |
| `hibernate-core` | `7.4.18.Final` | `ddl-auto: validate`, `open-in-view: false`, `show-sql: false`; core paths use JDBC | Low |
| `lettuce-core` | `7.8.0.RELEASE` | Redis client (Lua scripts, GEO, ZSET) | Low |
| `redis-authx-core` | **`0.1.1-beta2`** | Pre-release transitive dependency pulled by `lettuce-core` (`7.8.0.RELEASE`) | Informational supply-chain note (used only for optional pluggable Redis auth extensions) |
| `springdoc-openapi-starter-webmvc-ui` | `3.3.0` | Spring Boot 4 compatible line | Public `/docs` & `/v3/api-docs` intentional |
| `swagger-ui` | `5.36.0` | No direct CVE reported in checked feeds | Monitor DOMPurify/frontend updates |
| `snakeyaml` / `snakeyaml-engine` | `2.7` / `3.0.1` | Spring Boot config parsing only (no untrusted YAML input) | Low |
| `logback-classic` / `logback-core` | `1.6.8` | Logging runtime | Low |
| `commons-lang3` | `3.21.0` | Transitive utility library | Low |
| `aiohttp` (`simulator/requirements.txt`) | `3.14.5` | Dev/verification script only (not in Docker runtime); patches prior `3.14.3`/`3.14.4` CVEs | Patched release |
| Docker runtime base (`eclipse-temurin:21-jre`) | `jdk-21.0.13.1+2` | Digest observed: `sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b` | Floating tag in `Dockerfile`; recommend pinning digest + periodic rebuild |

## 3. Recommended Follow-Up Scans (Owner CI/CD)

1. Run **Trivy** against `tomato-live:hardened` (`trivy image --severity HIGH,CRITICAL tomato-live:hardened`) to audit OS packages inside `eclipse-temurin:21-jre` and generate a CycloneDX SBOM (`--format cyclonedx`).
2. Run **OSV-Scanner** or **OWASP Dependency-Check** in GitHub Actions against `pom.xml` and `simulator/requirements.txt`.
3. Enable **Dependabot** or **Renovate** to catch Spring Boot `4.2.2+` (which will bundle `jackson-databind 3.1.10+`) cleanly without manual BOM overrides.
4. Keep `pom.xml` free of speculative version overrides until a full `mvn clean verify` passes against the target patch release.
