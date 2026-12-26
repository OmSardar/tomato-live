# Tomato Live — Security Hardening Rollback Plan

> All changes in this hardening pass are **additive or strictly defensive** with **zero Flyway migrations**, **zero breaking API contract changes**, and **zero Railway/Cloudflare mutations**.

## 1. Before Deploying (Safe Git Rollback)

Because no commits or pushes were executed automatically, rollback before deployment is simply reverting local working-tree changes via the owner's preferred Git review workflow (for example inspecting `git diff` and restoring any specific file manually).

## 2. After Deploying to Railway (Fast Operational Rollback)

1. **Application Rollback (Preferred, < 1 min):**
   - In Railway → App Service → **Deployments**, click **Redeploy** on the previous verified deployment (commit `603fb6b`).
   - Because **no Flyway schema migration** was introduced, rolling back the application JAR is 100% database-compatible with zero data loss or migration repair needed.

2. **Targeted Configuration Rollback (No Redeploy Needed):**
   - `TOMATO_TRACKING_MAX_CONNECTIONS_PER_CUSTOMER`: Increase via Railway variable (default `25`) if an evaluator opens > 25 simultaneous SSE streams under one customer UUID.
   - `TOMATO_DISPATCH_MAX_SEARCH_RESULTS`: Increase via Railway variable (default `2000`, max `10000`) if a high-density test cluster exceeds 2,000 riders inside 5 km.
   - `SUPPORT_RATE_LIMIT_ENABLED`: Set `false` if needed to temporarily bypass Redis per-customer support rate limiting.
   - `GEMINI_ENABLED`: Set `false` to fall back cleanly to deterministic local intent routing.

3. **Targeted Code Rollback Triggers:**
   - **Swagger UI fails to load assets:** Relax `SWAGGER_CSP` in `SecurityConfig.java` (never remove API CSP).
   - **Unexpected `413 PAYLOAD_TOO_LARGE`:** Raise `DEFAULT_API_MAX_BYTES` in `RequestSizeLimitFilter.java` (keep webhook cap tight at `65_536`).
   - **Unexpected `403` on legitimate actors:** Inspect `users.enabled` and `users.role` rows in PostgreSQL; all legitimate actors created by `EvaluationService` have `enabled = true` and matching composite FK `(user_id, role)`.

4. **Database State Verification:**
   - No DDL changes were applied. Verify Flyway remains at version `v6` and run `simulator/audit.sql` read-only over a private connection if any anomaly is suspected.
