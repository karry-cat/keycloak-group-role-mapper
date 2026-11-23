# Keycloak setup

This page configures the realm side: groups, client roles, the shared client scope and the
mapper instance. It assumes the three-client topology described in the [README](../README.md).

## 1. The model

| Keycloak entity | Meaning in this design |
|---|---|
| Client role on `iot-campus-admin` | A permission: `admin`, `operator`, `viewer` |
| Top-level group (`acme-corp`) | A tenant |
| Sub-group (`acme-corp-admins`) | A role bucket inside a tenant |
| Group client-role mapping | Grants a client role to every member of a group |

Keycloak has no concept of "role of this user inside this group". A group role mapping applies
to **all** members of the group, so per-user-per-tenant roles are expressed with one sub-group
per role. A user who is `admin` in Acme and `viewer` in Globex is a member of
`acme-corp/acme-corp-admins` and `globex/globex-viewers`.

```
acme-corp
├── acme-corp-admins      → client role admin
├── acme-corp-operators   → client role operator
└── acme-corp-viewers     → client role viewer
globex
├── globex-admins         → client role admin
└── globex-viewers        → client role viewer
```

The mapper reads the roles of the group the user is a **direct member** of. If you would rather
map roles on the tenant group itself and let sub-groups only express membership, enable
`roles.inherited` on the mapper; see [mapper-reference.md](mapper-reference.md).

## 2. Create client roles

**Clients → `iot-campus-admin` → Roles → Create role.** Create `admin`, `operator`, `viewer`.
Client roles are namespaced to the client, which is exactly why the mapper needs to know which
client owns them.

## 3. Create groups and map roles

1. **Realm → Groups → Create group** for each tenant, then a sub-group per role inside it.
2. For each sub-group: **Role mapping → Assign role → Filter by clients → `iot-campus-admin`**,
   then pick the role.
3. Add users to the sub-group they belong to.

Do not map the roles on the tenant group unless `roles.inherited` is enabled. `GroupModel`
returns only the mappings *directly* set on the group the user belongs to; parent mappings are
not inherited automatically by this mapper.

## 4. Create one shared client scope

A mapper attached to a client's **dedicated** scope is only evaluated for that one client. That
is the usual reason a claim is present for the front end and absent for service clients.

1. **Realm → Client scopes → Create client scope**
   - Name: `group-roles`
   - Type: `Default`
   - Protocol: `openid-connect`
2. Open the scope → **Mappers → Add mapper → By configuration → Group Roles**.
3. Configure:

| Setting | Value |
|---|---|
| Token claim name | `group_roles` |
| Role source client | `iot-campus-admin` |
| Tenant group depth | `1` |
| Tenant attribute | *(empty)* |
| Include inherited roles | off |
| Omit claim when empty | on |
| Add to ID token / access token / userinfo / introspection | on |

`Role source client` is what makes service clients work. Without it the mapper uses the client
the token is issued to, which for `iot-campus-admin-service` and `user-service` is not the client
that owns the roles.

## 5. Assign the scope to the clients

For each of `iot-campus-admin`, `iot-campus-admin-service` and `user-service`:

**Clients → \<client\> → Client scopes → Add client scope → `group-roles` → Add (Default).**

Prefer explicit per-client assignment. Adding `group-roles` as a *realm default* client scope
puts the claim on every client in the realm, including ones that should not carry it.

## 6. Verify

**Clients → `iot-campus-admin-service` → Client scopes → Evaluate**, pick a user, then read
`group_roles` in the generated access token.

The Evaluate tab uses that client's effective scopes and the client's own session, so it catches
both failure modes: a scope that is not assigned (claim absent) and a role source that resolves
to the wrong client (claim empty or missing). Evaluate for `iot-campus-admin` as well and confirm
both tokens carry the same mapping.

## 7. How the three flows differ

| Flow | Token is issued to | Mapper behaviour |
|---|---|---|
| Browser login on `iot-campus-admin` | `iot-campus-admin` | Role source equals `azp`; works with or without the setting |
| Direct access grant with `client_id=iot-campus-admin-service` | `iot-campus-admin-service` | Needs `Role source client = iot-campus-admin` |
| Impersonation completed by `user-service` | `user-service` | Needs `Role source client = iot-campus-admin` |

If a service only **forwards** an existing user token, the mapper never runs for it and there is
nothing to configure on that client beyond token validation.

## 8. Guardrails

Group membership is now an authorization decision. Treat it as one:

- Only platform administrators may change groups or group role mappings. In Keycloak 26 this is
  controlled by admin permissions; make sure the account console cannot let a user join a group,
  and that service accounts cannot manage groups.
- Keep tenant group names slug-safe (`^[a-z0-9][a-z0-9-]*$`), or move the key to an attribute and
  set `Tenant attribute` — the claim key is copied verbatim into downstream authorization checks.
- If your resource servers validate `aud` rather than only the signature, add an **Audience**
  mapper to the service clients so the resource client appears in `aud`. A token minted by
  `iot-campus-admin-service` does not automatically carry `iot-campus-admin` as an audience.
- Group changes affect tokens only at the next issuance or refresh. Existing access tokens keep
  their claim until they expire — choose access-token lifetimes accordingly.
