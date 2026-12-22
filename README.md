# Keycloak Group Roles Mapper

A Keycloak OIDC protocol mapper that turns group memberships into tenant-scoped roles in the token:

```json
{
  "sub": "8f14e45f-ceea-467a-9c1e-8d3a0f1b7c22",
  "azp": "iot-campus-admin-service",
  "group_roles": {
    "acme-corp": ["admin"],
    "globex": ["operator", "viewer"]
  }
}
```

The claim is derived from Keycloak groups and group client-role mappings, so authorization stays stateless: the resource server compares the claim with the tenant in the request path and never calls back to Keycloak.

## How the claim is built

For each group the user is a **direct member** of:

1. Walk up `tenant.depth` parents (default `1`) to reach the *tenant group*. Skip the membership when the tree is shallower than that.
2. Use the tenant group's name as the key, or `tenant.attribute` when that attribute is present (falling back to the name when it is not).
3. Read the client roles **directly mapped** to the user's own group, for the configured *role source client*. With `roles.inherited` enabled, roles mapped to ancestor groups are added as well.
4. Merge memberships that point at the same tenant, de-duplicate and sort.

What is deliberately **not** included: roles granted to the user directly instead of to a group, roles expanded through composites, and groups the user is only indirectly a member of. Each of those would make the claim mean something other than "what this group grants in this tenant".

## Requirements

Keycloak 26.4.x and Java 21. The mapper is compiled against Keycloak 26.4.0. Keycloak's provider SPI is not stable across major versions — rebuild the JAR and run `kc.sh build` when you upgrade the server.

## Build

```bash
mvn -B verify
ls target/keycloak-group-role-mapper-*.jar
```

`verify` runs the unit tests. The JAR contains only the mapper classes and the generated `META-INF/services/org.keycloak.protocol.ProtocolMapper` entry; Keycloak APIs are `provided` and are not bundled. The `keycloak.version` property must match the version pinned in `keycloakify-starter-builder/manifest.json`.

## Release

The version lives in `pom.xml` and the release tag must match it. Bump the version, commit, then push the tag (`vX.Y.Z`). CI runs `mvn verify`, publishes `keycloak-group-role-mapper.jar` and dispatches to the builder, which pins the tag and the JAR sha256 in its `manifest.json`. Configure `BUILDER_DISPATCH_TOKEN` (and optionally `BUILDER_REPO`) in the repository settings.

## Install

```bash
cp target/keycloak-group-role-mapper-*.jar "$KEYCLOAK_HOME/providers/"
"$KEYCLOAK_HOME/bin/kc.sh" build
```

Restart Keycloak afterwards. No `--features` flag is needed. The mapper is listed under **Client scopes → \<scope\> → Mappers → Add mapper → By configuration → Group Roles**.

## Configure

Two settings decide whether the mapper works at all:

**1. Put the mapper on a realm-level client scope, not on a client's dedicated scope.** A dedicated scope belongs to exactly one client; every other client silently receives no claim. Create a scope such as `group-roles` and assign it as a default client scope on every client that must receive the claim.

**2. Set `Role source client` to the client that owns the roles**, whenever the token is minted by a client other than that owner.

### Topology with one front-end and two service clients

| Client | How it mints tokens | `azp` in the token | Role source |
|---|---|---|---|
| `iot-campus-admin` | browser login | `iot-campus-admin` | `iot-campus-admin` |
| `iot-campus-admin-service` | direct access grant | `iot-campus-admin-service` | `iot-campus-admin` |
| `user-service` | impersonation | `user-service` | `iot-campus-admin` |

One mapper instance in the shared `group-roles` scope, with `Role source client = iot-campus-admin`, produces the same claim for the same user regardless of which client requested the token.

The earlier version of this mapper read the roles of the client that requested the token. That is correct only for the front-end client; for the two service clients it looks up a role namespace they do not own, so the claim came out missing or empty. See [doc/troubleshooting.md](doc/troubleshooting.md) for the diagnostic steps.

## Configuration reference

| Setting | Config key | Default | Purpose |
|---|---|---|---|
| Token claim name | `claim.name` | `group_roles` | Claim to write. A dot creates a nested object (`app.group_roles`). |
| Role source client | `role.client.id` | *(empty)* | Client whose client roles are read. Empty means "the client the token is issued to". |
| Tenant group depth | `tenant.depth` | `1` | Parent hops between the user's group and the tenant key group. `0` = the group itself. |
| Tenant attribute | `tenant.attribute` | *(empty)* | Group attribute holding the tenant key; falls back to the group name. |
| Include inherited roles | `roles.inherited` | `false` | Also read roles mapped to ancestor groups of the user's group. |
| Omit claim when empty | `claim.omit.when.empty` | `true` | Emit nothing at all when the user holds no group roles. |
| Add to ID token | `id.token.claim` | `true` | Standard Keycloak switch. |
| Add to access token | `access.token.claim` | `true` | Standard Keycloak switch. |
| Add to userinfo | `userinfo.token.claim` | `true` | Standard Keycloak switch. |
| Add to introspection | `introspection.token.claim` | `true` | Standard Keycloak switch. |
| Add to lightweight access token | `lightweight.claim` | `false` | Only relevant if the client issues lightweight tokens. |

Exact semantics, worked examples and guarantees: [doc/mapper-reference.md](doc/mapper-reference.md).

## Documentation

- [doc/keycloak-setup.md](doc/keycloak-setup.md) — groups, roles, client scopes and verification in the admin console.
- [doc/mapper-reference.md](doc/mapper-reference.md) — every setting, the resolution algorithm, claim guarantees, cost.
- [doc/troubleshooting.md](doc/troubleshooting.md) — claim missing or empty, with the diagnostic order that finds the cause.
- [doc/application-integration.md](doc/application-integration.md) — Spring Security and front-end consumption of the claim.
- [doc/alternatives.md](doc/alternatives.md) — Organizations, authorization services, and the extension points left deliberately unused.
