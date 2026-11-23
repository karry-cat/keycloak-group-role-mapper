# Mapper reference

Everything the mapper does, why the defaults are what they are, and what it costs.

## Claim shape

```json
"group_roles": {
  "acme-corp": ["admin"],
  "globex": ["operator", "viewer"]
}
```

A JSON object whose keys are tenant identifiers and whose values are arrays of client role
names. Guarantees:

- **Sorted.** Tenant keys and role names are sorted, so the claim is byte-stable for the same
  input. That matters for diffing tokens, for caching, and for tests that compare tokens.
- **De-duplicated.** A user who is a member of both `acme-corp/admins` and `acme-corp/viewers`,
  where both groups grant `viewer`, gets `viewer` once.
- **No empty tenants.** A tenant appears only if at least one role was found.
- **Empty claim.** With `claim.omit.when.empty` on (the default) the claim is absent entirely
  when nothing was found. With it off, the claim is `{}`. Absence is the safer signal: "claim
  present" then means "at least one role".

## Algorithm

```
for each group G the user is a direct member of:
    T = ancestor of G, `tenant.depth` hops up      (skip if the tree is shallower)
    key = T[tenant.attribute] if non-blank else T.name   (skip if blank)
    roles = client roles directly mapped to G          for `role.client.id`
            + client roles mapped to G's ancestors     (only if `roles.inherited`)
    merge roles into result[key]
sort keys and roles
```

Two properties of Keycloak's model drive the design:

- `UserModel.getGroupsStream()` returns the user's **direct** memberships, not the ancestor chain.
- `GroupModel.getClientRoleMappingsStream(client)` returns roles **directly set on that group**
  (see `RoleMapperModel` in the server SPI). Parent mappings are not inherited — `hasRole()`
  walks parents, this method does not.

The mapper therefore never guesses what a hierarchy means. The depth of the tenant key and
whether inherited mappings count are configuration, not assumptions.

## Settings

| Config key | Type | Default | Meaning |
|---|---|---|---|
| `claim.name` | string | `group_roles` | Claim to write. A dot creates a nested object: `app.group_roles` becomes `{"app":{"group_roles":{…}}}`. Blank falls back to the default. |
| `role.client.id` | client list | *(empty)* | Client whose client roles are read. Empty means the client the token is issued to (`azp`). |
| `tenant.depth` | integer | `1` | Parent hops from the user's group to the group carrying the tenant key. `0` uses the user's group itself. Negative or non-numeric values log a warning and fall back to `1`. |
| `tenant.attribute` | string | *(empty)* | Group attribute read from the tenant group. Falls back to the group name when the attribute is absent or blank. |
| `roles.inherited` | boolean | `false` | Also read client roles mapped to ancestor groups of the user's group. |
| `claim.omit.when.empty` | boolean | `true` | Omit the claim when the result is empty. |
| `id.token.claim` | boolean | `true` | Add the claim to the ID token. |
| `access.token.claim` | boolean | `true` | Add the claim to the access token. |
| `userinfo.token.claim` | boolean | `true` | Add the claim to the userinfo response. |
| `introspection.token.claim` | boolean | `true` | Add the claim to token introspection responses. |
| `lightweight.claim` | boolean | `false` | Add the claim to lightweight access tokens, if the client issues them. |

Defaults are chosen so that an unconfigured mapper behaves like the original single-client
version: `group_roles`, parent group name, direct mappings only, claim omitted when empty.

## Worked examples

### Depth

User Alice is a member of `acme-corp/acme-corp-admins`, which maps `admin`.

| `tenant.depth` | Result |
|---|---|
| `0` | `{"acme-corp-admins": ["admin"]}` |
| `1` (default) | `{"acme-corp": ["admin"]}` |
| `2` | membership skipped — `acme-corp` has no parent |

Depth is per mapper instance, so one deployment can serve a two-level tree and another a
three-level tree without touching code.

### Tenant attribute

Tenant group `Acme Corp` with attribute `slug=acme-corp`:

| Configuration | Key |
|---|---|
| `tenant.attribute` empty | `Acme Corp` |
| `tenant.attribute = slug` | `acme-corp` |
| `tenant.attribute = slug`, attribute missing | `Acme Corp` (name fallback) |

Use this when group names are display names rather than identifiers, or when a tenant may be
renamed without invalidating every downstream authorization rule.

### Inherited roles

Tenant `acme-corp` maps `viewer`; sub-group `acme-corp-admins` maps `admin`.

| `roles.inherited` | Result for a member of `acme-corp-admins` |
|---|---|
| `false` | `{"acme-corp": ["admin"]}` |
| `true` | `{"acme-corp": ["admin", "viewer"]}` |

### Two role namespaces in one token

Role names are only unique inside a client. If two applications need their own group roles, add
a second mapper instance in the same client scope with a different claim name and a different
role source:

| Mapper | `role.client.id` | `claim.name` |
|---|---|---|
| Group Roles | `iot-campus-admin` | `group_roles` |
| Group Roles | `billing-admin` | `billing_group_roles` |

The alternative — one claim keyed by client — is described in
[alternatives.md](alternatives.md); it was rejected as the default because it breaks existing
consumers and exposes role names across clients.

## Failure behaviour

A protocol mapper runs inside token issuance. An exception thrown here fails the token request,
so this mapper never throws on configuration errors:

- Role source client not found in the realm → warning in the server log, no claim.
- No client session and no configured role source → debug message, no claim.
- Invalid `tenant.depth` → warning, default used.
- Member of a group with no mapped roles → the tenant is simply absent.

Watch for this line in the server log; it is the most common misconfiguration:

```
Group Roles mapper: role source client 'iot-campus-admin' does not exist in realm 'my-realm';
the 'group_roles' claim will not be added.
```

Because the warning is emitted per token, a persistent misconfiguration is noisy rather than
silent — which is the intended trade-off.

## Cost

Per mapper invocation the mapper runs one role-mapping lookup per group the user directly
belongs to. `setClaim` is invoked once per token type, so a normal token request (access token +
ID token) performs roughly twice that number of lookups. Keycloak caches roles per realm, so the
lookups are small indexed queries on the group-to-role table.

The cost scales with the number of direct memberships, not with the realm size. If users belong
to dozens of groups, either reduce memberships or make sure the mapper is only present on scopes
whose clients actually need the claim.

## Compatibility

- Compiled against Keycloak 26.4.0 with Java 21. Provider SPIs are not stable across major
  versions: rebuild against the server version you run, redeploy the JAR, and run `kc.sh build`.
- Registration is generated at compile time by `@AutoService(ProtocolMapper.class)`; the JAR
  contains `META-INF/services/org.keycloak.protocol.ProtocolMapper` with
  `com.karry.GroupRolesProtocolMapper`.
- The mapper implements `OIDCAccessTokenMapper`, `OIDCIDTokenMapper`, `UserInfoTokenMapper` and
  `TokenIntrospectionTokenMapper`. It is OIDC only; SAML is not supported.
