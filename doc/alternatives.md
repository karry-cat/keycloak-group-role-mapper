# Alternatives and extension points

What else could solve the problem, what it would cost, and which of those shapes are kept as
documented options rather than code.

## Keycloak Organizations

Keycloak 26 ships Organizations: a tenancy model with membership, domains, identity-provider
routing and an `organization` token claim. It is a better fit than groups for *who belongs to a
customer*.

It is **not** a replacement for this mapper, because as of Keycloak 26.4 — and the current main
branch — `OrganizationModel` exposes membership and domains but no roles. There is no
organization-scoped role mapping to read, so "admin in Acme, viewer in Globex" cannot be
expressed with Organizations today.

What Organizations would buy you now: a first-class membership model, IdP-per-organization
routing, and an `organization` claim that identifies the tenant directly instead of deriving it
from a group name. What it would not buy you: the roles.

If organization roles land in a future Keycloak release, the mapper's algorithm changes in one
place — the resolver is the only code that knows groups exist. That is the reason the resolution
logic is not mixed into the protocol adapter.

## Authorization Services or an external PDP

If the authorization question is more than "does this user hold role R in tenant T" — for
example per-resource permissions, delegation, approval workflows, or policy owned by the business
— a JWT claim is the wrong carrier. Options:

- **Keycloak Authorization Services (UMA)**: resource servers register resources and scopes,
  Keycloak evaluates policies at request time. Accurate and revocable per request; requires a
  call to Keycloak on the authorization path.
- **External PDP (OPA, Cedar, …)**: the token carries identity and tenant roles, the PDP decides.
  Good when policy changes independently of the application.

The group-role claim is complementary here: it is a compact input to a PDP, not a competitor.
Choose a PDP when policy must change without redeploying services; keep the claim when the
mapping itself is the policy.

## Realm roles instead of client roles

Client roles exist to namespace permissions to an application. Realm roles would remove the
`Role source client` setting entirely — roles would be global names like `acme-corp-admin`.

Trade-offs: realm role names collide across applications, they cannot be filtered per client in
the admin UI, and reusing the same realm for several products becomes fragile. Use realm roles
only if the realm serves exactly one application.

## Tenant key from a group attribute (implemented)

Available today as `Tenant attribute`. The tenant group carries `slug=acme-corp`; the mapper uses
it, and falls back to the group name when it is missing.

```
acme-corp
  attributes: { "slug": "acme-corp", "display_name": "Acme Corp" }
```

Why prefer it in a long-lived deployment: group names are display names, and renaming a group
must not silently invalidate every downstream authorization rule. Why not make it mandatory:
provisioning discipline. A missing attribute falls back to the name rather than dropping the
tenant, so a partially provisioned realm still produces a claim.

## Roles as group attributes instead of sub-groups

An alternative to one sub-group per role: store `roles=admin,operator` on the tenant group and
read it in the mapper.

Rejected as the default. It bypasses Keycloak's role model: no referential integrity when a
client role is deleted, no role cache, no admin-console role picker, no audit trail of role
assignment, and role names become free text. Sub-groups cost more clicks but every assignment
goes through Keycloak's own role mapping, which is what a security review wants to see.

## Client-namespaced claim (documented, not implemented)

If one token must carry roles from several clients and the consumers can tolerate a shape
change:

```json
"group_roles": {
  "iot-campus-admin": { "acme-corp": ["admin"] },
  "billing-admin":    { "acme-corp": ["viewer"] }
}
```

What it would cost: every existing consumer breaks; role names leak across clients; the token
grows with each client; and the front end needs to know its own client ID to read its slice.

The implemented alternative is one mapper instance per client with a distinct claim name
(`group_roles`, `billing_group_roles`). Same information, no cross-client leakage, no breaking
change, no extra code path. The namespaced shape stays documented for the case where a single
consumer genuinely needs one combined claim.

## A custom Keycloak SPI for role resolution

Keycloak's native extension point for a mapper's behaviour is `ProviderConfigProperty`: every
setting renders in the admin console, is stored per mapper instance, and needs no redeploy. A
custom SPI (a `ProviderFactory` plus implementations) would allow deploying *new resolution
algorithms* as separate JARs.

Not done, deliberately. It would add a second deployment artifact, a second versioning contract
against the Keycloak server, and a discovery mechanism, to replace a resolver that is forty lines
long. The cost is paid by everyone who installs the plugin; the benefit is only realised the day
a third-party algorithm actually exists.

The seam is in place if that day comes: `GroupRoleResolver` takes a parsed `GroupRolesConfig` and
the Keycloak model interfaces, and knows nothing about the request. Adding a strategy means
adding a config value and a branch there — not touching the protocol adapter, the claim writer,
or the tests for either.
