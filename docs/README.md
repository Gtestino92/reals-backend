# Reals Backend Documentation

This directory is the canonical documentation set for the project. Architecture,
configuration, security, data-retention and commons files describe current
behavior. Technical-debt files describe remaining known work and decisions; they
should not preserve completed work as history.

## Files

### Current behavior and configuration

- `architecture.md`: backend structure, layers and infrastructure boundaries.
- `configuration.md`: profile and environment variable reference, Java 21 baseline and dependency update policy.
- `data-retention.md`: account, media and safety-data retention behavior.
- `admin-auth.md`: administrative Google + TOTP authentication, grants and operator runbook.
- `phone-verification.md`: optional phone possession verification (DEV-only), security boundary, key rotation, rollout and Web handoff.
- `security-mvp.md`: MVP security posture and explicit limitations.
- `storage-r2-configuration.md`: S3-compatible setup for shared/dev/prod-like application media storage, including R2 and hosted MinIO.
- `matchmaking-ranking.md`: matching ranking modes and calibration notes.
- `operational-state-model.md`: persisted operational state and lifecycle notes.
- `user-reliability-score.md`: reliability-score model; disabled in the base configuration and enabled by default in `dev` and `prod`.

### Deployment and operations

- `dev-deployment.md`: **current** DEV runbook (Railway, Aiven PostgreSQL, Cloudflare R2, Cloudflare Pages, Firebase), separating confirmed facts, configuration requirements and unverified settings.
- `dev-smoke-checklist.md`: manual DEV smoke checklist for external providers, provider isolation and admin/safety readiness.
- `aws-dev-deployment.md`: alternative manual AWS dev runbook (OIDC/SSM/EC2); not the current DEV deployment.
- `aws-prod-deployment.md`: available AWS production deployment procedure, rollback modes and Flyway N-1 policy; its infrastructure statements are documented historical state, not re-verified.
- `deployment-inventory-and-aws-dev-plan.md`: historical July 2026 deployment inventory and AWS planning analysis.
- `lifecycle-job-manual-test-plan.md`: manual checks for lifecycle jobs.
- `lifecycle-diagnostics.sql`, `engagement-capacity-diagnostics.sql`: manual read-only diagnostic queries.

### Development and testing

- `local-development.md`: local profiles, H2/PostgreSQL, auth and run notes.
- `testing.md`: automated test strategy and focused test commands.

### Remaining work

- `technical-debt-mvp.md`: remaining known backend work that blocks controlled MVP/beta usage.
- `technical-debt-prod.md`: remaining production-readiness work, lifecycle/performance follow-ups and production/future-product decisions.
- `security-technical-debt.md`: deferred security hardening register with priorities and acceptance criteria.

### Historical assessments and handoffs

These are kept as assessment and remediation evidence. Their headers name the
current owning documents; do not treat them as current requirements.

- `authorization-assessment-phase1.md`: backend authorization assessment and follow-up remediation.
- `media-security-assessment-phase2.md`: private media and session isolation assessment.
- `web-admin-integration-handoff.md`: backend-to-Web administrative authentication handoff.

## Commons

- `commons/api.md`: current HTTP endpoints exposed by controllers.
- `commons/domain.md`: entities, enums, relationships and core invariants.
- `commons/openapi.yaml`: formal OpenAPI contract for API clients and tooling.
- `commons/state-machine.md`: allowed state transitions and lock behavior.
- `commons/user-flow.md`: end-to-end backend flow from profile creation to connection closure.

`AGENTS.md` at the repository root is the primary instruction file for AI coding agents. `.aiassistant/rules/` contains JetBrains AI Assistant rules derived from the same source of truth.
