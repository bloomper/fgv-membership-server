# fgv-membership-server

The API of Medlemskap, FGV's application for memberships and membership fees. The product spec is in
[`fgv-membership-spec`](../fgv-membership-spec/docs/product-spec.md).

Spring Boot 4, Java 25, MySQL with Flyway, Spring for GraphQL, Spring Security as an OAuth2 resource server for FGV's
Keycloak.

## What is here

| Package        | What it does                                                                                              |
|----------------|-----------------------------------------------------------------------------------------------------------|
| `registration` | `POST /api/registration` (Turnstile, rate limits, creates the user in Keycloak, sends the verification link) and `POST /api/registration/verify`. Removes accounts never verified |
| `access`       | Which applications a user may use and with which roles; `RoleLadder` makes `ADMIN` include `EDITOR` and `USER`; the audit of changes |
| `admin`        | GraphQL for administrators (`ADMIN`): list, find, activate, deactivate, reject, edit, set access and roles |
| `keycloak`     | Keycloak's admin REST API, with `fgv-membership-service`                                                  |
| `mail`         | The emails Keycloak's `fgv-admin-notification` used to send, and the payment mails                        |
| `membership`   | Memberships per spexare and year, and the feed Spexregister pulls (`SYNC`)                                 |
| `payment`      | Fees, payment requests, payments (Swish, bankgiro, bank transfer) and refunds, reminders, revival requests |
| `bank`         | Import of bank statements, matching of transactions to payment requests (`TREASURER`)                       |
| `board`        | Members, renewals, personal payment links (`/api/personal`, public: the token is the key), Excel exports  |
| `application`  | Applications for a membership, decided by the board                                                        |
| `external`     | What other applications call: `/api/external/payments` and `/api/external/lookup` (`PAYMENT`), default access |
| `maintenance`  | The scheduled jobs, which an administrator can also run on demand; ShedLock runs each in one container at a time |
| `mcp`          | A read-only MCP server at `/api/mcp` for AI assistants: the caller's own membership, requests, fees and application; for the board the number of members per year and of applications waiting |

The API guide (REST Docs and the GraphQL guide) is served from `/docs` and built from `src/main/asciidoc`.

## Running

```shell
./gradlew test                # unit tests
./gradlew integrationTest     # needs Docker: MySQL and Keycloak in Testcontainers
./gradlew check               # both, with coverage
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun   # needs MySQL and Keycloak, see Local stack
```

## Local stack

Like the other FGV servers, this one has a `docker-compose.yaml` that runs next to `fgv-infra-deploy`'s local stack
(Keycloak, Mailpit and the proxy on the Docker network `fgv-local`):

```shell
scripts/init-secrets.sh          # random database passwords in .docker/secrets (the placeholders are CHANGE_ME)
scripts/configure-keycloak.sh    # copies the secret of fgv-membership-service from the local Keycloak, and tells
                                 # the web's .env.local about the fgv-membership client
docker compose up -d             # MySQL and the API image; the API is reached at https://api.membership.fgv.local.nu:8443
```

To run the API from the IDE instead, publish MySQL's port by uncommenting `ports` in `docker-compose.yaml`, start only
`membership-mysql`, and run the `local` profile (port 8090, management port 9010) with
`SPRING_DATASOURCE_URL=jdbc:mysql://localhost:3313/membership` and the user and password of `.docker/secrets`. The
proxy sends `api.membership.fgv.local.nu` to the container, or to port 8090 on the host when the container is not up.
The secret files are committed as placeholders (`git update-index --skip-worktree` is done by the scripts), and
`.docker` is otherwise ignored, so a new secret file is added with `git add -f`.

## Sample data

`API_IMPORT_SAMPLE_DATA=true` (in `.env`, or `membership.data.import-sample-data`) replaces everything with sample data at
every start, as in the other FGV servers; it is refused in the `production` profile. It needs, running:

- fgv-infra-deploy's sample users (`bin/seed-users.sh --local`): `admin@fgv.nu`, `editor@fgv.nu`, `user@fgv.nu`,
  `treasurer@fgv.nu` and `no-access@fgv.nu` are used by their fixed ids, and their accounts are never changed;
- Spexregister with its sample data: the spexare are the ones linked to `member01@fgv.nu` to `member45@fgv.nu`.

It creates fee levels, memberships over several years in every status (also life, support, family and a revival's), requests
that are open, reported, paid by hand or by bank transfer, personal links (`sample-personal-link-open` and
`sample-personal-link-reported` are the tokens), applications and an audit trail. The one thing it does in Keycloak is to
create two accounts waiting for approval (`pending.verified@fgv.nu`, `pending.unverified@fgv.nu`) when missing.
Two sample bank statements, one per bank format and with references of requests that are still open, are written to
`API_SAMPLE_STATEMENT_DIR` (`.docker/api/sample_data` with Docker Compose, otherwise `./data/sample_data`), to upload as the treasurer.

## Requests that share a membership

Since December 2026 one request at a time pays for a membership. Before that, someone could have two open requests for the
same year, such as the yearly fee and the life fee, and one could change what the other paid for. The upgrade does not guess
which was meant. These queries, run once after it, find what a treasurer should look at:

```sql
-- Memberships on more than one request that is not cancelled: cancel the one that should not be paid, refund a double payment
SELECT m.id, m.spexare_id, m.account_id, m.membership_year, m.status, m.lifetime,
       GROUP_CONCAT(CONCAT(r.reference, ' ', r.status, ' ', r.amount, ' kr') ORDER BY r.pk SEPARATOR ', ') AS requests
FROM payment_request_membership prm
         JOIN payment_request r ON r.pk = prm.request_pk AND r.status <> 'CANCELLED'
         JOIN membership m ON m.id = prm.membership_id
GROUP BY m.id, m.spexare_id, m.account_id, m.membership_year, m.status, m.lifetime
HAVING COUNT(*) > 1;

-- Paid, but the membership does not count and was not refunded: another request took it away
SELECT r.reference, r.amount, m.id, m.spexare_id, m.account_id, m.membership_year, m.status
FROM payment_request r
         JOIN payment_request_membership prm ON prm.request_pk = r.pk
         JOIN membership m ON m.id = prm.membership_id
WHERE r.status = 'MATCHED' AND m.status NOT IN ('PAID', 'WAIVED')
  AND NOT EXISTS (SELECT 1 FROM refund f JOIN refund_membership fm ON fm.refund_pk = f.pk WHERE f.request_pk = r.pk AND fm.membership_id = m.id);

-- A life membership for less than any life fee, or a yearly one for as much as a life fee
SELECT r.reference, r.status, r.amount, m.id, m.spexare_id, m.membership_year, m.status, prm.lifetime
FROM payment_request r
         JOIN payment_request_membership prm ON prm.request_pk = r.pk
         JOIN membership m ON m.id = prm.membership_id
WHERE r.status <> 'CANCELLED' AND r.payer_label IS NULL
  AND prm.lifetime = (r.amount < (SELECT MIN(amount) FROM fee_level WHERE lifetime));
```

## Configuration

| Variable                           | Purpose                                                                              |
|------------------------------------|--------------------------------------------------------------------------------------|
| `API_KEYCLOAK_URL`, `API_KEYCLOAK_REALM` | Keycloak and the realm                                                         |
| `API_KEYCLOAK_SERVICE_CLIENT_SECRET` | The secret of `fgv-membership-service`                                             |
| `API_TURNSTILE_SECRET_KEY`         | Turnstile's secret key. **Without it registration is refused**; the `local` profile skips the check. Cloudflare's test secret `1x0000000000000000000000000000000AA` always passes, `2x0000000000000000000000000000000AA` always fails |
| `API_REGISTRATION_NOTIFY_RECIPIENTS` | Comma-separated emails told when a new user has verified their address             |
| `API_SECURITY_AUTHORIZED_PARTIES`  | Clients (`azp`) whose access tokens are accepted: the web and the applications that call the API |
| `API_PAYMENT_*`, `API_SPEXREGISTER_GRAPHQL_URL`, `API_SYNC_NOTIFY_URLS`, `API_DEFAULT_ACCESS_EXCLUDED` | Where members pay, and the neighbouring applications |
| `API_WEB_URL`                      | Medlemskap Web, used in links in emails                                              |
| `API_BASE_URL`                     | The API's public address (`https://API_HOST/api`); the MCP endpoint's tokens must have `…/api/mcp` as audience |
| `API_KEYCLOAK_MCP_CLIENT_ID`       | The client whose tokens the MCP endpoint accepts (`fgv-membership-mcp`)              |
| `SPRING_MAIL_*`, `SMTP_PASSWORD`, `MAIL_FROM` | The mail relay (Spring Mail; the password is a secret) and the sender     |
| `MYSQL_API_USER_PASSWORD`          | Database password; also read from `/run/secrets`                                     |

The applications and their ladders of roles are `membership.applications` in `application.yml`. Granting a role grants
every role before it; revoking a role revokes every role after it. Service roles are not listed, so they cannot be
given to people.

## Keycloak

`fgv-membership-service` needs the `realm-management` roles `manage-users`, `view-users`, `query-users`,
`query-groups`, `view-clients` and `view-realm`, which `fgv-keycloak`'s realm gives it. Keycloak keeps passwords and
sessions; Medlemskap sets a user's password only by asking Keycloak to email an *update password* link.

MCP clients sign in with the public client `fgv-membership-mcp` (PKCE, consent), whose tokens carry the MCP endpoint as
audience (`MEMBERSHIP_MCP_URL` in the realm). The MCP endpoint accepts only those tokens, and the rest of the API never
does. Each tool checks the role it needs (`USER`, or `BOARD` for the board's numbers), since the tools don't go through the
GraphQL controllers that check roles.

## License

Apache 2.0.
